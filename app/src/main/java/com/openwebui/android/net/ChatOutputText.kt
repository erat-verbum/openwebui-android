package com.openwebui.android.net

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Extracts the assistant answer text Open WebUI shows as the reply.
 *
 * Open WebUI output lists can contain intermediate assistant messages around tool calls
 * (`message`, `function_call`, `function_call_output`, `reasoning`, ...). The UI folds the work
 * and shows the trailing message block as the answer, so notification previews and chat snapshots
 * must prefer that trailing block instead of joining every intermediate message into the text.
 */
internal fun extractChatOutputText(element: JsonElement?): String? {
    if (element == null || element is JsonNull) return null
    return when (element) {
        is JsonPrimitive -> if (element.isString) {
            element.content.trim().takeIf { it.isNotEmpty() }
        } else {
            null
        }

        is JsonObject -> extractOutputObject(element)
        is JsonArray -> extractOutputArray(element)
        else -> null
    }
}

private fun extractOutputArray(array: JsonArray): String? {
    var lastWorkIndex = -1
    val messages = mutableListOf<Pair<Int, String>>()
    for ((index, part) in array.withIndex()) {
        when (part) {
            is JsonObject -> {
                if (part.stringOrNull("type") == TYPE_MESSAGE) {
                    val text = extractMessageText(part)
                    if (!text.isNullOrBlank()) messages += index to text
                } else {
                    lastWorkIndex = index
                }
            }

            is JsonPrimitive -> {
                if (part.isString) {
                    if (part.content.isNotBlank()) messages += index to part.content
                } else {
                    lastWorkIndex = index
                }
            }

            else -> lastWorkIndex = index
        }
    }
    if (messages.isNotEmpty()) {
        val trailing = messages.filter { it.first > lastWorkIndex }
        val chosen = if (trailing.isNotEmpty()) {
            trailing.joinToString("\n") { it.second }
        } else {
            messages.last().second
        }
        return collapseWhitespace(chosen)
    }
    val combined = array.mapNotNull { part ->
        when (part) {
            is JsonPrimitive -> if (part.isString) part.content else null
            is JsonObject -> extractOutputObject(part)
            is JsonArray -> extractChatOutputText(part)
            else -> null
        }
    }.joinToString(" ")
    return collapseWhitespace(combined)
}

private fun extractOutputObject(obj: JsonObject): String? {
    val type = obj.stringOrNull("type")
    if (type in IGNORED_OUTPUT_TYPES) return null
    if (type == TYPE_MESSAGE) return collapseWhitespace(extractMessageText(obj).orEmpty())
    return extractObjectText(obj)
}

private fun extractMessageText(obj: JsonObject): String? = when (val content = obj["content"]) {
    null, is JsonNull -> null
    is JsonPrimitive -> if (content.isString) content.content else null
    is JsonArray -> content.joinToString("") { extractContentPartText(it) }
    is JsonObject -> extractContentPartText(content)
    else -> null
}

private fun extractContentPartText(element: JsonElement?): String = when (element) {
    is JsonPrimitive -> if (element.isString) element.content else ""
    is JsonObject -> {
        val type = element.stringOrNull("type")
        if (type in IGNORED_OUTPUT_TYPES) "" else element.stringOrNull("text").orEmpty()
    }

    is JsonArray -> element.joinToString("") { extractContentPartText(it) }
    else -> ""
}

private fun extractObjectText(obj: JsonObject): String? {
    val type = obj.stringOrNull("type")
    if (type in IGNORED_OUTPUT_TYPES) return null
    if (type == TYPE_MESSAGE) return collapseWhitespace(extractMessageText(obj).orEmpty())
    for (key in OBJECT_TEXT_KEYS) {
        val value = obj[key] ?: continue
        val extracted = when (value) {
            is JsonPrimitive -> if (value.isString) value.content else null
            is JsonObject -> extractOutputObject(value)
            is JsonArray -> extractChatOutputText(value)
            else -> null
        }
        if (!extracted.isNullOrBlank()) return extracted
    }
    return null
}

private fun collapseWhitespace(text: String): String? {
    val collapsed = text.replace(WHITESPACE_REGEX, " ").trim()
    return collapsed.takeIf { it.isNotEmpty() }
}

private fun JsonObject.stringOrNull(key: String): String? {
    val primitive = this[key] as? JsonPrimitive ?: return null
    return if (primitive.isString) primitive.content else null
}

private const val TYPE_MESSAGE = "message"
private val WHITESPACE_REGEX = Regex("\\s+")
private val IGNORED_OUTPUT_TYPES = setOf(
    "reasoning",
    "function_call",
    "function_call_output",
    "web_search",
    "web_search_call",
    "file_search_call",
    "computer_call",
    "open_webui:code_interpreter",
    "machine:run_command",
    "execute:python",
    "tool",
    "tool_call",
    "tool_calls",
    "tool_result",
    "mcp",
)
private val OBJECT_TEXT_KEYS = listOf("content", "text", "value", "message")
