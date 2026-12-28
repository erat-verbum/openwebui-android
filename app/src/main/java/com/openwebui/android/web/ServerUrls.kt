package com.openwebui.android.web

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.net.URLEncoder

/** Returns the configured server URL normalized to a trailing-slash base path. */
internal fun normalizedBaseUrl(serverUrl: String): HttpUrl {
    val parsed = serverUrl.trim().toHttpUrlOrNull()
        ?: throw IllegalArgumentException("Server URL must be http(s)")
    val basePath = parsed.encodedPath.trimEnd('/')
    return parsed.newBuilder()
        .encodedPath(if (basePath.isEmpty()) "/" else "$basePath/")
        .encodedQuery(null)
        .encodedFragment(null)
        .build()
}

/** Scheme://host[:port] origin used to scope document-start scripts and permission prompts. */
internal fun serverOrigin(baseUrl: HttpUrl): String =
    baseUrl.newBuilder()
        .encodedPath("/")
        .encodedQuery(null)
        .encodedFragment(null)
        .build()
        .toString()
        .trimEnd('/')

/** True when [sourceOrigin] is exactly the configured server's origin (no path/query/fragment). */
internal fun isAllowedWebMessageOrigin(sourceOrigin: String?, baseUrl: HttpUrl): Boolean {
    val origin = sourceOrigin?.trim().orEmpty()
    if (origin.isEmpty()) return false
    val normalized = if (origin.endsWith("/")) origin else "$origin/"
    val parsed = normalized.toHttpUrlOrNull() ?: return false
    if (parsed.encodedPath != "/") return false
    if (parsed.encodedQuery != null || parsed.encodedFragment != null) return false
    if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) return false
    return parsed.scheme == baseUrl.scheme &&
        parsed.host.equals(baseUrl.host, ignoreCase = true) &&
        parsed.port == baseUrl.port
}

/** Only main-frame messages from the configured server origin may reach the native bridge. */
internal fun isAllowedBridgeSource(
    isMainFrame: Boolean,
    sourceOrigin: String?,
    baseUrl: HttpUrl,
): Boolean = isMainFrame && isAllowedWebMessageOrigin(sourceOrigin, baseUrl)

/**
 * Like [isAllowedBridgeSource], and additionally requires [pageUrl] (the current top-level page)
 * to be on the configured server and under its base path. Rejects a null/blank page URL so
 * sibling paths on the same origin cannot reach the bridge.
 */
internal fun isAllowedBridgeSource(
    isMainFrame: Boolean,
    sourceOrigin: String?,
    baseUrl: HttpUrl,
    pageUrl: String?,
): Boolean {
    if (!isMainFrame || !isAllowedWebMessageOrigin(sourceOrigin, baseUrl)) return false
    val parsed = pageUrl?.trim()?.toHttpUrlOrNull() ?: return false
    return isUrlUnderBasePath(parsed, baseUrl)
}

/** True when [encodedPath] is the configured base path itself or a descendant of it. */
internal fun isPathUnderBasePath(encodedPath: String?, baseUrl: HttpUrl): Boolean {
    val path = encodedPath.orEmpty()
    if (!path.startsWith("/")) return false
    val base = baseUrl.encodedPath
    if (base == "/") return true
    val baseNoSlash = base.trimEnd('/')
    return path == baseNoSlash || path.startsWith("$baseNoSlash/")
}

/** True when [url] has the configured scheme, host, port and is under the base path. */
internal fun isUrlUnderBasePath(url: HttpUrl, baseUrl: HttpUrl): Boolean {
    if (url.scheme != baseUrl.scheme) return false
    if (!url.host.equals(baseUrl.host, ignoreCase = true)) return false
    if (url.port != baseUrl.port) return false
    return isPathUnderBasePath(url.encodedPath, baseUrl)
}

/** Convenience overload for string URLs; unparseable or non-http(s) URLs are rejected. */
internal fun isUrlUnderBasePath(url: String?, baseUrl: HttpUrl): Boolean {
    val parsed = url?.trim()?.toHttpUrlOrNull() ?: return false
    return isUrlUnderBasePath(parsed, baseUrl)
}

/**
 * Native token bridging needs both the origin-scoped WebMessageListener and document-start
 * injection. Without document-start support the shim would install too late to be safe, so the
 * whole native bridge is disabled and the page falls back to normal browser login.
 */
internal fun supportsNativeWebBridge(
    messageListenerSupported: Boolean,
    documentStartSupported: Boolean,
): Boolean = messageListenerSupported && documentStartSupported

/** Absolute chat URL under the server's base path (supports a path prefix). */
internal fun chatUrl(baseUrl: HttpUrl, chatId: String): String {
    val encoded = URLEncoder.encode(chatId, Charsets.UTF_8.name()).replace("+", "%20")
    return baseUrl.toString() + "c/" + encoded
}

/** True when two URLs point to the same page path on the same origin (query/fragment ignored). */
internal fun isSameWebPage(current: String?, target: String?): Boolean {
    val a = current?.toHttpUrlOrNull() ?: return false
    val b = target?.toHttpUrlOrNull() ?: return false
    return a.scheme == b.scheme &&
        a.host == b.host &&
        a.port == b.port &&
        a.encodedPath.trimEnd('/') == b.encodedPath.trimEnd('/')
}
