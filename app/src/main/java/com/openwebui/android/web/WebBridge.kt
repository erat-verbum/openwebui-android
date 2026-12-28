package com.openwebui.android.web

import com.openwebui.android.auth.TokenProvider
import com.openwebui.android.core.AppForeground
import com.openwebui.android.core.cleanChatTitle
import com.openwebui.android.data.SettingsStore
import com.openwebui.android.notify.PendingChatTracker
import com.openwebui.android.notify.ReplyWatchStarter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.Base64

internal data class SaveDownloadRequest(
    val filename: String,
    val mimeType: String,
    val data: ByteArray,
)

/** Validates and decodes a `saveDownload` payload; rejects malformed or oversized data. */
internal fun parseSaveDownload(
    filename: String?,
    mimeType: String?,
    base64Data: String?,
    maxBytes: Int = MAX_SAVED_DOWNLOAD_BYTES,
): SaveDownloadRequest? {
    if (base64Data.isNullOrEmpty()) return null
    if (maxBytes < 1) return null
    val maxEncodedLength = (maxBytes.toLong() + 2L) / 3L * 4L
    if (base64Data.length.toLong() > maxEncodedLength) return null
    val bytes = try {
        Base64.getDecoder().decode(base64Data)
    } catch (_: Throwable) {
        return null
    }
    if (bytes.isEmpty() || bytes.size > maxBytes) return null
    return SaveDownloadRequest(
        filename = sanitizeDownloadFilename(filename),
        mimeType = normalizeDownloadMimeType(mimeType),
        data = bytes,
    )
}

/**
 * Handles JSON messages posted by the page's `window.__owuiNative` WebMessageListener object.
 * Pure (no WebView/Android types) so it can be unit tested; the controller dispatches calls off
 * the main thread. Never throws and never logs tokens or downloaded content.
 *
 * Request format: `{"id":<id>,"method":"...","args":[...]}`. Requests with a positive `id` get a
 * JSON reply `{"id":..,"ok":true,"result":...}` or `{"id":..,"ok":false,"error":"..."}`; messages
 * without an id (or id 0) are fire-and-forget and return null.
 *
 * Methods:
 * - `refreshToken(force)` -> result `{token, expiresAt}` or `null` (signed out); error
 *   `"unavailable"` when the refresh failed while a stored session still exists.
 * - `isForeground()` -> `true` when an app activity is visible in the foreground.
 * - `onReplyStarted(chatId, title)` -> fire-and-forget tracking (gated by settings).
 * - `webSignedOut` -> fire-and-forget callback to the host.
 * - `saveDownload(filename, mimeType, base64)` -> fire-and-forget blob/data download callback
 *   (validated and size-capped; content is never logged).
 */
class WebBridge(
    private val tokenProvider: TokenProvider,
    private val pendingChatTracker: PendingChatTracker,
    private val replyWatchStarter: ReplyWatchStarter,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val settingsStore: SettingsStore? = null,
    private val onWebSignedOut: () -> Unit = {},
    private val onChatOpened: (String) -> Unit = {},
    private val onSaveDownload: (String, String, ByteArray) -> Unit = { _, _, _ -> },
    private val appForeground: () -> Boolean = { AppForeground.isForeground.value },
) {
    /**
     * Handles one message from the page. Returns the reply JSON string when the request expects a
     * reply, otherwise null.
     */
    fun handleMessage(raw: String?): String? {
        val request = parseBridgeRequest(raw) ?: return null
        val replyId = request.replyId
        return try {
            when (request.method) {
                "refreshToken" -> handleRefreshToken(request, replyId)
                "isForeground" -> handleIsForeground(replyId)
                "onReplyStarted" -> {
                    handleReplyStarted(request.args)
                    null
                }
                "webSignedOut" -> {
                    try {
                        onWebSignedOut()
                    } catch (_: Throwable) {
                    }
                    null
                }
                "onChatOpened" -> {
                    handleChatOpened(request.args)
                    null
                }
                "saveDownload" -> {
                    handleSaveDownload(request.args)
                    null
                }
                else -> if (replyId != null) errorEnvelope(replyId, "unknown_method") else null
            }
        } catch (_: Throwable) {
            if (replyId != null) errorEnvelope(replyId, "unavailable") else null
        }
    }

    private fun handleRefreshToken(request: BridgeRequest, replyId: JsonElement?): String? {
        if (replyId == null) return null
        val forceArg = request.args.getOrNull(0) as? JsonPrimitive
        val force = when {
            forceArg == null -> false
            forceArg.isString -> forceArg.content.equals("true", ignoreCase = true)
            else -> forceArg.booleanOrNull ?: false
        }
        val lease = try {
            runBlocking(Dispatchers.IO) { tokenProvider.accessTokenLease(force) }
        } catch (_: Throwable) {
            null
        }
        val token = lease?.token
        if (token.isNullOrBlank()) {
            val hasSession = try {
                runBlocking(Dispatchers.IO) { tokenProvider.hasSession() }
            } catch (_: Throwable) {
                false
            }
            return if (hasSession) {
                errorEnvelope(replyId, "unavailable")
            } else {
                okEnvelope(replyId, null)
            }
        }
        val now = nowMillis()
        val expiresAt = lease?.expiresAtMillis?.let { (it / 1000L).coerceAtLeast(0L) }
            ?: try {
                accessTokenExpiresAtSeconds(token, now)
            } catch (_: Throwable) {
                now / 1000 + FALLBACK_ACCESS_TOKEN_LIFETIME_SECONDS
            }
        val result = buildJsonObject {
            put("token", token)
            put("expiresAt", expiresAt)
        }
        return okEnvelope(replyId, result)
    }

    private fun handleIsForeground(replyId: JsonElement?): String? {
        if (replyId == null) return null
        return okEnvelope(replyId, JsonPrimitive(appForeground()))
    }

    private fun handleReplyStarted(args: JsonArray) {
        val first = args.getOrNull(0)
        val chatId: String?
        val title: String?
        if (first is JsonObject) {
            chatId = first.stringField("chat_id") ?: first.stringField("chatId")
            title = first.stringField("title")
        } else {
            chatId = (first as? JsonPrimitive)?.takeIf { it.isString }?.content
            title = (args.getOrNull(1) as? JsonPrimitive)?.takeIf { it.isString }?.content
        }
        val id = chatId?.trim().orEmpty()
        if (id.isEmpty()) return
        val cleanedTitle = cleanChatTitle(title)
        track(id, cleanedTitle)
    }

    private fun handleChatOpened(args: JsonArray) {
        val first = args.getOrNull(0)
        val chatId = if (first is JsonObject) {
            first.stringField("chat_id") ?: first.stringField("chatId")
        } else {
            (first as? JsonPrimitive)?.takeIf { it.isString }?.content
        }?.trim().orEmpty()
        if (chatId.isEmpty()) return
        try {
            onChatOpened(chatId)
        } catch (_: Throwable) {
        }
    }

    private fun handleSaveDownload(args: JsonArray) {
        val filenameArg = (args.getOrNull(0) as? JsonPrimitive)
            ?.takeIf { it.isString }?.content
        val mimeArg = (args.getOrNull(1) as? JsonPrimitive)
            ?.takeIf { it.isString }?.content
        val dataArg = (args.getOrNull(2) as? JsonPrimitive)
            ?.takeIf { it.isString }?.content ?: return
        val parsed = parseSaveDownload(filenameArg, mimeArg, dataArg) ?: return
        try {
            onSaveDownload(parsed.filename, parsed.mimeType, parsed.data)
        } catch (_: Throwable) {
        }
    }

    private fun track(chatId: String, title: String) {
        if (!repliesAllowed()) return
        try {
            pendingChatTracker.track(chatId, title)
            try {
                replyWatchStarter.start()
            } catch (_: Throwable) {
            }
        } catch (_: Throwable) {
        }
    }

    private fun repliesAllowed(): Boolean {
        val store = settingsStore ?: return true
        return try {
            val settings = runBlocking(Dispatchers.IO) { store.current() }
            settings.notificationsEnabled && settings.nativeFeaturesAvailable
        } catch (_: Throwable) {
            false
        }
    }

    private fun okEnvelope(id: JsonElement, result: JsonElement?): String =
        buildJsonObject {
            put("id", id)
            put("ok", true)
            put("result", result ?: JsonNull)
        }.toString()

    private fun errorEnvelope(id: JsonElement, error: String): String =
        buildJsonObject {
            put("id", id)
            put("ok", false)
            put("error", error)
        }.toString()
}

private fun JsonObject.stringField(key: String): String? {
    val value = this[key] as? JsonPrimitive ?: return null
    return if (value.isString) value.content else null
}

internal data class BridgeRequest(
    val replyId: JsonElement?,
    val method: String,
    val args: JsonArray,
)

internal fun parseBridgeRequest(raw: String?): BridgeRequest? {
    if (raw.isNullOrBlank()) return null
    return try {
        val obj = Json.parseToJsonElement(raw) as? JsonObject ?: return null
        val method = obj.stringField("method")?.trim().orEmpty()
        if (method.isEmpty()) return null
        val args = obj["args"] as? JsonArray ?: JsonArray(emptyList())
        BridgeRequest(
            replyId = replyIdOf(obj["id"]),
            method = method,
            args = args,
        )
    } catch (_: Throwable) {
        null
    }
}

private fun replyIdOf(element: JsonElement?): JsonElement? {
    if (element == null || element is JsonNull) return null
    val primitive = element as? JsonPrimitive ?: return null
    val content = primitive.content
    if (primitive.isString) {
        if (content.isBlank() || content == "0") return null
        return primitive
    }
    if (content == "0") return null
    return primitive
}
