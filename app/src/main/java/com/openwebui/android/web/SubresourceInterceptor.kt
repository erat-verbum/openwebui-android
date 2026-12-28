package com.openwebui.android.web

import android.webkit.WebResourceResponse
import com.openwebui.android.auth.TokenProvider
import kotlinx.coroutines.runBlocking
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.HttpUrl
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Replays same-origin WebView subresource requests (images, media, citation iframes, PDFs,
 * avatars, file content) through OkHttp with a fresh native bearer token. Only non-main-frame
 * GET/HEAD requests under the configured base path and without an existing Authorization header
 * are touched. Redirects are disabled so the bearer can never follow to another origin.
 */
internal class WebSubresourceInterceptor(
    private val baseUrl: HttpUrl,
    private val tokenProvider: TokenProvider,
) {
    private val closed = AtomicBoolean(false)
    private val activeCalls = ConcurrentHashMap.newKeySet<Call>()
    private val client: OkHttpClient = OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    /** True when [method], [isForMainFrame], scope and headers make this request eligible. */
    fun shouldIntercept(
        url: HttpUrl,
        method: String,
        isForMainFrame: Boolean,
        headers: Map<String, String>,
    ): Boolean {
        if (closed.get()) return false
        if (isForMainFrame) return false
        if (!method.equals("GET", ignoreCase = true) && !method.equals("HEAD", ignoreCase = true)) {
            return false
        }
        if (!isUrlUnderBasePath(url, baseUrl)) return false
        // Static SPA assets do not need bearer auth; intercept only backend API requests (file
        // content, images, media) so the WebView can load/cache bundles directly.
        if (!isApiPathUnderBasePath(url.encodedPath, baseUrl)) return false
        if (headers.keys.any { it.equals("Authorization", ignoreCase = true) }) return false
        return true
    }

    /** Returns a streamed WebResourceResponse, or null when WebView should handle the request. */
    fun intercept(
        url: HttpUrl,
        method: String,
        isForMainFrame: Boolean,
        headers: Map<String, String>,
    ): WebResourceResponse? {
        if (!shouldIntercept(url, method, isForMainFrame, headers)) return null
        val token = fetchToken(forceRefresh = false) ?: return null
        if (closed.get()) return null

        var response = execute(buildRequest(url, method, headers, token)) ?: return null
        if (response.code == 401) {
            try {
                runBlocking { tokenProvider.onUnauthorized(token) }
            } catch (_: Throwable) {
            }
            val refreshed = fetchToken(forceRefresh = false)
            if (!refreshed.isNullOrBlank() && refreshed != token && !closed.get()) {
                response.close()
                response = execute(buildRequest(url, method, headers, refreshed)) ?: return null
            } else if (closed.get()) {
                response.close()
                return null
            }
        }
        return toWebResourceResponse(response)
    }

    /** Cancels in-flight calls and releases the dedicated OkHttp client. */
    fun close() {
        if (!closed.compareAndSet(false, true)) return
        for (call in activeCalls) {
            try {
                call.cancel()
            } catch (_: Throwable) {
            }
        }
        activeCalls.clear()
        try {
            client.dispatcher.cancelAll()
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        } catch (_: Throwable) {
        }
    }

    private fun fetchToken(forceRefresh: Boolean): String? {
        return try {
            runBlocking { tokenProvider.accessToken(forceRefresh) }
        } catch (_: Throwable) {
            null
        }
    }

    private fun buildRequest(
        url: HttpUrl,
        method: String,
        headers: Map<String, String>,
        token: String,
    ): Request {
        val builder = Request.Builder().url(url).method(method.uppercase(), null)
        for ((name, value) in headers) {
            if (name.isNotBlank() && !isSkippedRequestHeader(name)) {
                builder.header(name, value)
            }
        }
        builder.header("Authorization", "Bearer $token")
        return builder.build()
    }

    private fun execute(request: Request): Response? {
        if (closed.get()) return null
        val call = client.newCall(request)
        activeCalls.add(call)
        return try {
            call.execute()
        } catch (_: Throwable) {
            null
        } finally {
            activeCalls.remove(call)
        }
    }

    private fun toWebResourceResponse(response: Response): WebResourceResponse? {
        val body = response.body
        if (body == null) {
            response.close()
            return null
        }
        // Android's WebResourceResponse rejects 3xx status codes. Redirects are disabled on this
        // client so the bearer is never forwarded; let WebView handle the redirect itself.
        if (response.code in 300..399) {
            response.close()
            return null
        }
        val contentType = response.header("Content-Type")
        val (mimeType, encoding) = parseContentType(contentType)
        val responseHeaders = LinkedHashMap<String, String>()
        for (index in 0 until response.headers.size) {
            val name = response.headers.name(index)
            val value = response.headers.value(index)
            if (!isSkippedResponseHeader(name)) responseHeaders[name] = value
        }
        val reason = response.message.ifBlank {
            if (response.code in 200..299) "OK" else "Error"
        }
        return WebResourceResponse(
            mimeType,
            encoding,
            response.code,
            reason,
            responseHeaders,
            ResponseInputStream(response, body.byteStream()),
        )
    }
}

/** Parses a Content-Type header into (mime type, encoding or null). */
internal fun parseContentType(contentType: String?): Pair<String, String?> {
    val trimmed = contentType?.trim().orEmpty()
    if (trimmed.isEmpty()) return "application/octet-stream" to null
    val mediaType = trimmed.toMediaTypeOrNull()
    if (mediaType != null) {
        val mime = mediaType.type.lowercase() + "/" + mediaType.subtype.lowercase()
        val charset = try {
            mediaType.charset(null)
        } catch (_: Throwable) {
            null
        }
        return mime to (charset?.name()?.lowercase() ?: defaultEncodingFor(mime))
    }
    val mime = trimmed.substringBefore(';').trim().lowercase()
    if (mime.isEmpty() || !mime.contains('/')) return "application/octet-stream" to null
    val charset = Regex(
        """charset\s*=\s*"?([^";\s]+)""",
        RegexOption.IGNORE_CASE,
    ).find(trimmed)?.groupValues?.getOrNull(1)?.trim('"')
    return mime to (
        charset?.takeIf { it.isNotEmpty() }?.lowercase() ?: defaultEncodingFor(mime)
    )
}

private fun defaultEncodingFor(mime: String): String? =
    if (
        mime.startsWith("text/") ||
        mime == "application/json" ||
        mime == "application/javascript" ||
        mime == "application/x-javascript" ||
        mime == "application/xml" ||
        mime == "image/svg+xml"
    ) {
        "utf-8"
    } else {
        null
    }

private val SKIPPED_REQUEST_HEADERS = setOf(
    "host",
    "accept-encoding",
    "connection",
    "content-length",
    "authorization",
    "transfer-encoding",
    "keep-alive",
    "proxy-authorization",
    "proxy-connection",
    "te",
    "trailer",
    "upgrade",
    "content-encoding",
)

private val SKIPPED_RESPONSE_HEADERS = setOf(
    "connection",
    "keep-alive",
    "proxy-authenticate",
    "proxy-authorization",
    "te",
    "trailer",
    "transfer-encoding",
    "upgrade",
    "content-length",
    "content-encoding",
)

internal fun isSkippedRequestHeader(name: String): Boolean =
    name.lowercase() in SKIPPED_REQUEST_HEADERS

internal fun isSkippedResponseHeader(name: String): Boolean =
    name.lowercase() in SKIPPED_RESPONSE_HEADERS

/** True when [encodedPath] is an `/api/...` path under the configured base path. */
internal fun isApiPathUnderBasePath(encodedPath: String?, baseUrl: HttpUrl): Boolean {
    val path = encodedPath.orEmpty()
    if (!path.startsWith("/")) return false
    val basePath = baseUrl.encodedPath.trimEnd('/')
    val prefix = if (basePath.isEmpty()) "/api/" else "$basePath/api/"
    return path == prefix.trimEnd('/') || path.startsWith(prefix)
}

/** Streams the OkHttp body and closes the owning Response when the stream is closed. */
internal class ResponseInputStream(
    private val response: Response,
    private val delegate: InputStream,
) : InputStream() {
    override fun read(): Int = delegate.read()

    override fun read(b: ByteArray): Int = delegate.read(b)

    override fun read(b: ByteArray, off: Int, len: Int): Int = delegate.read(b, off, len)

    override fun available(): Int = delegate.available()

    override fun skip(n: Long): Long = delegate.skip(n)

    override fun markSupported(): Boolean = delegate.markSupported()

    override fun mark(readlimit: Int) = delegate.mark(readlimit)

    override fun reset() = delegate.reset()

    override fun close() {
        try {
            delegate.close()
        } catch (_: Throwable) {
        } finally {
            response.close()
        }
    }
}
