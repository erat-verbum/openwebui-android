package com.openwebui.android.share

import java.net.URI
import java.net.URISyntaxException
import java.util.Locale
import kotlin.math.roundToLong

/** Content shared into Open WebUI from another app (R6, D5). */
sealed interface SharedContent {
    data class Text(val text: String, val isLink: Boolean) : SharedContent

    data class Attachment(
        val uriString: String,
        val mimeType: String,
        val displayName: String? = null,
    ) : SharedContent
}

/** Result of parsing a share intent. [text] is optional shared text accompanying an attachment. */
data class SharePayload(
    val content: SharedContent,
    val text: String? = null,
)

sealed interface ShareParseResult {
    data class Valid(val payload: SharePayload) : ShareParseResult
    data class Invalid(val message: String) : ShareParseResult
}

/** Pure parsing and validation of share intents, independent of Android (D5). */
object SharePayloadParser {
    const val ACTION_SEND = "android.intent.action.SEND"
    const val ACTION_PROCESS_TEXT = "android.intent.action.PROCESS_TEXT"

    const val MAX_ATTACHMENT_BYTES = 25L * 1024 * 1024
    const val MAX_ATTACHMENT_LABEL = "25 MB"

    const val NOTHING_TO_SHARE = "Nothing to share."
    const val UNSUPPORTED_TYPE =
        "This type of content isn't supported. Share text, a link, an image, a PDF, or a document."
    const val MISSING_FILE = "This shared item has no file to attach."
    const val UNSUPPORTED_URI = "This shared item can't be opened."
    const val EMPTY_FILE = "This file is empty."
    const val FILE_TOO_LARGE = "This file is too large. The limit is $MAX_ATTACHMENT_LABEL."

    private val SUPPORTED_DOCUMENT_MIME_TYPES = setOf(
        "application/pdf",
        "application/msword",
        "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
        "application/vnd.ms-excel",
        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
        "application/vnd.ms-powerpoint",
        "application/vnd.openxmlformats-officedocument.presentationml.presentation",
        "text/csv",
        "text/markdown",
        "text/x-markdown",
        "application/rtf",
        "text/rtf",
    )

    fun normalizeMimeType(mimeType: String?): String =
        mimeType.orEmpty().substringBefore(';').trim().lowercase()

    /**
     * Only `content://` URIs may be opened. Exported share intents can carry `file://` URIs for
     * app-private files, which the resolver would otherwise open under our own UID.
     */
    fun isContentUri(uri: String?): Boolean {
        val trimmed = uri?.trim().orEmpty()
        if (trimmed.isEmpty()) return false
        return try {
            val parsed = URI(trimmed)
            parsed.scheme.equals("content", ignoreCase = true) && !parsed.authority.isNullOrBlank()
        } catch (_: URISyntaxException) {
            false
        }
    }

    fun isSupportedMimeType(mimeType: String?): Boolean {
        val mime = normalizeMimeType(mimeType)
        return mime.startsWith("image/") || mime in SUPPORTED_DOCUMENT_MIME_TYPES
    }

    /** True when [text] is a single http(s) URL. */
    fun isLink(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty() || trimmed.any { it.isWhitespace() }) return false
        return trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true)
    }

    fun parse(
        action: String?,
        mimeType: String?,
        text: String? = null,
        streamUri: String? = null,
        subject: String? = null,
        processText: String? = null,
        streamSize: Long? = null,
    ): ShareParseResult = when (action) {
        ACTION_PROCESS_TEXT -> parseText(processText)
        ACTION_SEND -> {
            val mime = normalizeMimeType(mimeType)
            when {
                mime == "text/plain" && !streamUri.isNullOrBlank() ->
                    parseAttachment(mime, streamUri, text, subject, streamSize)
                mime == "text/plain" -> parseText(text)
                isSupportedMimeType(mime) -> parseAttachment(mime, streamUri, text, subject, streamSize)
                else -> ShareParseResult.Invalid(UNSUPPORTED_TYPE)
            }
        }
        else -> ShareParseResult.Invalid(NOTHING_TO_SHARE)
    }

    private fun parseText(raw: String?): ShareParseResult {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return ShareParseResult.Invalid(NOTHING_TO_SHARE)
        return ShareParseResult.Valid(
            SharePayload(SharedContent.Text(text, isLink(text))),
        )
    }

    private fun parseAttachment(
        mime: String,
        streamUri: String?,
        text: String?,
        subject: String?,
        streamSize: Long?,
    ): ShareParseResult {
        val uri = streamUri?.trim().orEmpty()
        if (uri.isEmpty()) return ShareParseResult.Invalid(MISSING_FILE)
        if (!isContentUri(uri)) return ShareParseResult.Invalid(UNSUPPORTED_URI)
        if (streamSize != null && streamSize > MAX_ATTACHMENT_BYTES) {
            return ShareParseResult.Invalid(FILE_TOO_LARGE)
        }
        val displayName = subject?.trim()?.takeIf { it.isNotEmpty() }
        val sharedText = text?.trim()?.takeIf { it.isNotEmpty() }
        return ShareParseResult.Valid(
            SharePayload(SharedContent.Attachment(uri, mime, displayName), text = sharedText),
        )
    }
}

/** Lightweight attachment info resolved without reading the file bytes. */
data class AttachmentPreview(
    val fileName: String,
    val mimeType: String,
    val sizeBytes: Long? = null,
)

/** Early rejection for sizes known from metadata; streaming checks in `load` stay authoritative. */
internal fun validateAttachmentSize(sizeBytes: Long?): String? = when {
    sizeBytes == null -> null
    sizeBytes <= 0L -> SharePayloadParser.EMPTY_FILE
    sizeBytes > SharePayloadParser.MAX_ATTACHMENT_BYTES -> SharePayloadParser.FILE_TOO_LARGE
    else -> null
}

internal fun fallbackAttachmentFileName(uriString: String, hint: String?): String {
    val raw = hint?.trim()?.takeIf { it.isNotEmpty() }
        ?: uriString.substringAfterLast('/').substringBefore('?').trim().takeIf { it.isNotEmpty() }
        ?: "attachment"
    return raw.substringAfterLast('/').substringAfterLast('\\').ifBlank { "attachment" }
}

internal fun formatFileSize(bytes: Long): String {
    if (bytes < 1024L) return "$bytes B"
    val units = listOf("KB", "MB", "GB")
    var value = bytes.toDouble()
    var unitIndex = -1
    while (value >= 1024.0 && unitIndex < units.lastIndex) {
        value /= 1024.0
        unitIndex++
    }
    val unit = units[unitIndex]
    val formatted = if (value >= 10.0) {
        value.roundToLong().toString()
    } else {
        String.format(Locale.US, "%.1f", value)
    }
    return "$formatted $unit"
}

internal fun attachmentPreviewDetails(preview: AttachmentPreview): String =
    listOfNotNull(
        preview.mimeType.trim().takeIf { it.isNotEmpty() },
        preview.sizeBytes?.let(::formatFileSize),
    ).joinToString(" · ")
