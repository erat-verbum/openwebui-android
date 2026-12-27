package com.openwebui.android.auth

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.InputStream
import java.io.OutputStream

internal sealed interface CallbackParseResult {
    data object Ignore : CallbackParseResult
    data class Accepted(val code: String) : CallbackParseResult
    data class Failed(val message: String) : CallbackParseResult
}

internal object LoopbackCallback {
    private const val CALLBACK_PATH = "/callback"
    private const val MAX_HEADER_BYTES = 8 * 1024

    /** Reads the request target from an HTTP request without reading more than 8KB. */
    fun readRequestTarget(input: InputStream): String? {
        val buffer = ByteArray(MAX_HEADER_BYTES)
        var size = 0
        var lineStart = 0
        var lineIndex = 0
        var requestLine: ByteArray? = null
        var headerComplete = false
        while (size < buffer.size) {
            val next = try {
                input.read()
            } catch (_: Exception) {
                return null
            }
            if (next < 0) break
            buffer[size++] = next.toByte()
            if (next != '\n'.code) continue
            var lineEnd = size - 1
            if (lineEnd > lineStart && buffer[lineEnd - 1] == '\r'.code.toByte()) lineEnd--
            val lineLength = lineEnd - lineStart
            if (lineIndex == 0) {
                if (lineLength > 0) requestLine = buffer.copyOfRange(lineStart, lineEnd)
            } else if (lineLength == 0) {
                headerComplete = true
                break
            }
            lineIndex++
            lineStart = size
        }
        val line = requestLine ?: return null
        if (!headerComplete) return null
        val requestLineText = String(line, Charsets.ISO_8859_1)
        val parts = requestLineText.split(' ')
        if (parts.size < 2) return null
        return parts[1].takeIf { it.isNotEmpty() }
    }

    fun parseCallbackTarget(target: String?, expectedState: String): CallbackParseResult {
        if (target.isNullOrBlank()) return CallbackParseResult.Ignore
        val url = resolveLocalUrl(target) ?: return CallbackParseResult.Ignore
        if (url.encodedPath != CALLBACK_PATH) return CallbackParseResult.Ignore
        val returnedState = url.queryParameter("state")
        // Require the matching state before accepting either success or error callbacks so a
        // local process cannot abort or spoof a browser sign-in without knowing the state.
        if (returnedState == null || returnedState != expectedState) return CallbackParseResult.Ignore
        val error = url.queryParameter("error")
        val errorDescription = url.queryParameter("error_description")
        val code = url.queryParameter("code")
        return when {
            error != null && error.isNotBlank() -> CallbackParseResult.Failed(
                errorDescription?.takeIf { it.isNotBlank() } ?: error,
            )
            error != null -> CallbackParseResult.Failed(
                errorDescription?.takeIf { it.isNotBlank() } ?: "Sign-in was not completed.",
            )
            code.isNullOrBlank() -> CallbackParseResult.Failed("Sign-in was not completed.")
            else -> CallbackParseResult.Accepted(code)
        }
    }

    fun writeCallbackResponse(output: OutputStream, success: Boolean) {
        val message = if (success) {
            "Sign-in complete. You can return to the app."
        } else {
            "Sign-in was not completed. You can close this window."
        }
        val html = "<!doctype html><html><body><p>$message</p></body></html>"
        val body = html.toByteArray(Charsets.UTF_8)
        val status = if (success) "200 OK" else "400 Bad Request"
        val header = "HTTP/1.1 $status\r\nContent-Type: text/html; charset=utf-8\r\n" +
            "Content-Length: ${body.size}\r\nConnection: close\r\n\r\n"
        output.write(header.toByteArray(Charsets.US_ASCII))
        output.write(body)
        output.flush()
    }

    private fun resolveLocalUrl(target: String): HttpUrl? {
        if (!target.startsWith("/") || target.startsWith("//")) return null
        return "http://127.0.0.1$target".toHttpUrlOrNull()
    }
}
