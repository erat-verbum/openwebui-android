package com.openwebui.android.notify

import com.openwebui.android.core.cleanChatTitle

/** Pure formatting helpers for notification text (D8, R12). */
object ReplyTextFormatter {
    private const val FALLBACK_REPLY = "Your reply is ready."
    private const val FALLBACK_ERROR = "The reply failed."
    private const val ERROR_PREFIX = "Reply failed: "
    private const val FALLBACK_TITLE = "New chat"

    private val fenceLine = Regex("(?m)^[ \\t]*```[^\\n]*$")
    private val imageLink = Regex("!\\[([^\\]]*)]\\(([^)]*)\\)")
    private val link = Regex("\\[([^\\]]*)]\\(([^)]*)\\)")
    private val inlineCode = Regex("`([^`]*)`")
    private val autolink = Regex("<((?:https?|mailto):[^>\\s]+)>")
    private val heading = Regex("(?m)^[ \\t]{0,3}#{1,6}[ \\t]*")
    private val headingTrailer = Regex("(?m)[ \\t]+#+[ \\t]*$")
    private val blockquote = Regex("(?m)^[ \\t]*(?:>[ \\t]?)+")
    private val listMarker = Regex("(?m)^[ \\t]*(?:[-*+]|\\d+[.)])[ \\t]+")
    private val horizontalRule = Regex("(?m)^[ \\t]*(?:[-*_][ \\t]*){3,}$")
    private val escapedChar = Regex("\\\\([\\\\`*\\[\\]()#+\\-_.!>])")
    private val starEmphasis = Regex("[*~]+")
    private val underscoreEmphasis = Regex("(?<![\\w])_+|_+(?![\\w])")
    private val whitespace = Regex("\\s+")

    /** Clean, collapse and shorten reply text for a notification body. */
    fun summariseReply(text: String?, maxChars: Int = 180): String {
        if (maxChars <= 0) return ""
        val cleaned = cleanMarkdown(text)
        if (cleaned.isEmpty()) return truncate(FALLBACK_REPLY, maxChars)
        return truncate(cleaned, maxChars)
    }

    /** Readable short failure preview. */
    fun summariseError(error: String?, maxChars: Int = 180): String {
        if (maxChars <= 0) return ""
        val cleaned = cleanWhitespace(error)
        if (cleaned.isEmpty()) return truncate(FALLBACK_ERROR, maxChars)
        if (maxChars <= ERROR_PREFIX.length) return truncate(cleaned, maxChars)
        return ERROR_PREFIX + truncate(cleaned, maxChars - ERROR_PREFIX.length)
    }

    /** Chat title for a notification, with a fallback for untitled new chats. */
    fun notificationTitle(title: String?): String {
        val cleaned = cleanChatTitle(title)
        return if (cleaned.isEmpty()) FALLBACK_TITLE else cleaned
    }

    private fun cleanMarkdown(text: String?): String {
        if (text.isNullOrBlank()) return ""
        var result = text
        result = fenceLine.replace(result, " ")
        result = imageLink.replace(result) { match ->
            val alt = match.groupValues[1].trim()
            if (alt.isNotEmpty()) " $alt " else " ${match.groupValues[2].trim()} "
        }
        result = link.replace(result) { match ->
            val label = match.groupValues[1].trim()
            if (label.isNotEmpty()) " $label " else " ${match.groupValues[2].trim()} "
        }
        result = inlineCode.replace(result) { match -> match.groupValues[1] }
        result = autolink.replace(result) { match -> match.groupValues[1] }
        result = escapedChar.replace(result) { match -> match.groupValues[1] }
        result = headingTrailer.replace(result, "")
        result = heading.replace(result, "")
        result = blockquote.replace(result, "")
        result = horizontalRule.replace(result, " ")
        result = listMarker.replace(result, "")
        result = starEmphasis.replace(result, "")
        result = underscoreEmphasis.replace(result, "")
        return cleanWhitespace(result)
    }

    private fun cleanWhitespace(text: String?): String {
        if (text == null) return ""
        return whitespace.replace(text, " ").trim()
    }

    /** Shortens [text] to at most [maxChars], appending a single ellipsis when cut. */
    private fun truncate(text: String, maxChars: Int): String {
        if (maxChars <= 0) return ""
        if (text.length <= maxChars) return text
        if (maxChars == 1) return "…"
        val limit = maxChars - 1
        var cut = text.substring(0, limit)
        if (cut.isNotEmpty() && cut.last().isHighSurrogate()) {
            cut = cut.dropLast(1)
        }
        val lastSpace = cut.lastIndexOf(' ')
        val boundary = if (lastSpace > 0) cut.substring(0, lastSpace).trimEnd() else cut.trimEnd()
        return boundary + "…"
    }
}
