package com.openwebui.android.notify

import com.openwebui.android.net.extractChatOutputText
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Pure Engine.IO v4 packet helpers (D9: no third-party Socket.IO dependency). */
object EngineIoCodec {
    const val OPEN = "0"
    const val CLOSE = "1"
    const val PING = "2"
    const val PONG = "3"
    const val MESSAGE = "4"
    const val SOCKET_CONNECT = "40"
    const val SOCKET_DISCONNECT = "41"
    const val SOCKET_EVENT = "42"
    const val SOCKET_CONNECT_ERROR = "44"

    fun isOpen(frame: String): Boolean = frame.startsWith(OPEN)
    fun isClose(frame: String): Boolean = frame == CLOSE
    fun isPing(frame: String): Boolean = frame.startsWith(PING)
    fun isSocketConnect(frame: String): Boolean = frame.startsWith(SOCKET_CONNECT)
    fun isSocketDisconnect(frame: String): Boolean = frame == SOCKET_DISCONNECT || frame.startsWith("$SOCKET_DISCONNECT/")
    fun isSocketEvent(frame: String): Boolean = frame.startsWith(SOCKET_EVENT)
    fun isSocketConnectError(frame: String): Boolean = frame.startsWith(SOCKET_CONNECT_ERROR)

    /** Engine.IO pong matching a ping such as `2` or `2probe`. */
    fun pongFor(pingFrame: String): String? =
        if (isPing(pingFrame)) PONG + pingFrame.substring(PING.length) else null

    /** Socket.IO CONNECT for the default namespace with the bearer access token as auth. */
    fun connectPacket(token: String?): String {
        val auth = buildJsonObject {
            if (!token.isNullOrBlank()) put("token", token)
        }
        return SOCKET_CONNECT + auth.toString()
    }
}

/** Parsed chat lifecycle notification from the Open WebUI `events` socket channel. */
data class ChatEvent(
    val chatId: String,
    val type: String,
    val done: Boolean = false,
    val replyText: String? = null,
    val error: String? = null,
    val title: String? = null,
    val hasUpcomingReply: Boolean = false,
)

/** Pure parser for Socket.IO event frames carrying Open WebUI chat completion/error/title events. */
object SocketIoCodec {
    const val EVENT_COMPLETION = "chat:completion"
    const val EVENT_ERROR = "chat:message:error"
    const val EVENT_TITLE = "chat:title"
    private const val EVENTS_CHANNEL = "events"

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    /**
     * Parses frames of the form `42["events", {chat_id, message_id, data: {type, data: {...}}}]`
     * into a [ChatEvent]. Returns null for unrelated, internal or malformed frames.
     */
    fun parseEvent(text: String): ChatEvent? {
        if (!text.startsWith(EngineIoCodec.SOCKET_EVENT)) return null
        val payload = text.substring(EngineIoCodec.SOCKET_EVENT.length)
        val array = parseJson(payload) as? JsonArray ?: return null
        val eventName = (array.getOrNull(0) as? JsonPrimitive)
            ?.takeIf { it.isString }
            ?.content
            ?: return null
        if (eventName != EVENTS_CHANNEL) return null

        val wrapper = toObject(array.getOrNull(1)) ?: return null
        if (isInternal(wrapper)) return null

        val chatId = wrapper.stringOrNull("chat_id")?.takeIf { it.isNotBlank() } ?: return null
        val data = toObject(wrapper["data"]) ?: return null
        if (isInternal(data)) return null

        val type = data.stringOrNull("type") ?: return null
        return when (type) {
            EVENT_TITLE -> {
                val title = extractTitleData(data["data"]) ?: return null
                ChatEvent(chatId = chatId, type = type, title = title)
            }

            EVENT_COMPLETION, EVENT_ERROR -> {
                val inner = toObject(data["data"]) ?: return null
                if (isInternal(inner)) return null
                val done = inner.booleanOrNull("done") == true
                when (type) {
                    EVENT_COMPLETION -> ChatEvent(
                        chatId = chatId,
                        type = type,
                        done = done,
                        replyText = extractReplyText(inner),
                        error = extractCompletionError(inner),
                        title = extractTitle(inner),
                        hasUpcomingReply = inner.booleanOrNull("has_upcoming_reply") == true,
                    )

                    else -> ChatEvent(
                        chatId = chatId,
                        type = type,
                        done = done,
                        replyText = null,
                        error = extractErrorText(inner["error"]) ?: "",
                        title = extractTitle(inner),
                    )
                }
            }

            else -> null
        }
    }

    private fun extractReplyText(inner: JsonObject): String? {
        val outputText = extractChatOutputText(inner["output"])
        if (!outputText.isNullOrBlank()) return outputText
        val content = inner["content"]
        if (content is JsonPrimitive && content.isString) {
            val text = content.content
            if (text.isNotBlank()) return text
        }
        return null
    }

    private fun extractCompletionError(inner: JsonObject): String? {
        val element = inner["error"] ?: return null
        if (element is JsonNull) return null
        return extractErrorText(element) ?: ""
    }

    private fun extractTitleData(element: JsonElement?): String? = when (element) {
        is JsonPrimitive -> if (element.isString) element.content.trim().takeIf { it.isNotEmpty() } else null
        is JsonObject -> extractTitle(element)
        else -> null
    }

    private fun extractTitle(inner: JsonObject): String? {
        val primitive = inner["title"] as? JsonPrimitive ?: return null
        if (!primitive.isString) return null
        return primitive.content.trim().takeIf { it.isNotEmpty() }
    }

    private fun extractErrorText(element: JsonElement?): String? {
        if (element == null || element is JsonNull) return null
        return when (element) {
            is JsonPrimitive -> element.content.trim().takeIf { it.isNotEmpty() }
            is JsonObject -> ERROR_TEXT_KEYS.firstNotNullOfOrNull { key ->
                element[key]?.let { extractErrorText(it) }
            }
            is JsonArray -> element
                .mapNotNull { extractErrorText(it) }
                .joinToString(" ")
                .trim()
                .takeIf { it.isNotEmpty() }
            else -> null
        }
    }

    private fun isInternal(obj: JsonObject): Boolean = obj.booleanOrNull("internal") == true

    private fun parseJson(text: String): JsonElement? = runCatching { json.parseToJsonElement(text) }.getOrNull()

    private fun toObject(element: JsonElement?): JsonObject? = when (element) {
        is JsonObject -> element
        is JsonPrimitive -> if (element.isString) parseJson(element.content) as? JsonObject else null
        else -> null
    }

    private fun JsonObject.stringOrNull(key: String): String? {
        val primitive = this[key] as? JsonPrimitive ?: return null
        return if (primitive.isString) primitive.content else null
    }

    private fun JsonObject.booleanOrNull(key: String): Boolean? {
        val primitive = this[key] as? JsonPrimitive ?: return null
        if (primitive is JsonNull) return null
        return when (primitive.content.lowercase()) {
            "true" -> true
            "false" -> false
            else -> null
        }
    }

    private val ERROR_TEXT_KEYS = listOf("content", "message", "detail", "error", "text")
}


/**
 * Maps a parsed socket chat event to the tracker outcome it represents (errors win over done;
 * completion with `has_upcoming_reply` is intermediate; title events have no outcome).
 */
internal fun chatEventOutcome(event: ChatEvent): ReplyOutcome? = when {
    event.type == SocketIoCodec.EVENT_ERROR || event.error != null ->
        ReplyOutcome.Failed(event.chatId, event.error.orEmpty())

    event.type == SocketIoCodec.EVENT_COMPLETION && event.done && !event.hasUpcomingReply ->
        ReplyOutcome.Ready(event.chatId, event.replyText.orEmpty())

    else -> null
}
