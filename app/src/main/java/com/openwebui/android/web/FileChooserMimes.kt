package com.openwebui.android.web

import android.webkit.MimeTypeMap

internal data class ChooserMimeTypes(
    val type: String,
    val extras: List<String>,
)

private val MIME_TYPE_REGEX =
    Regex("""^[a-z0-9][a-z0-9!#${'$'}&^_.+-]*/(?:\*|[a-z0-9][a-z0-9!#${'$'}&^_.+-]*)${'$'}""")

/**
 * Resolves a WebView file-input `accept` list (which may contain MIME types, subtype wildcards,
 * and extension-only entries like `.json`) to an Android picker type and optional
 * `EXTRA_MIME_TYPES` list.
 */
internal fun resolveChooserMimeTypes(acceptTypes: List<String>): ChooserMimeTypes {
    val resolved = LinkedHashSet<String>()
    for (raw in acceptTypes) {
        for (part in raw.split(',')) {
            val token = part.trim()
            if (token.isEmpty()) continue
            if (token == "*/*") return ChooserMimeTypes("*/*", emptyList())
            if (token.startsWith(".") && token.length > 1) {
                val extension = token.substring(1).lowercase()
                val mime = try {
                    MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension)
                } catch (_: Throwable) {
                    null
                }
                if (!mime.isNullOrBlank()) resolved += mime.lowercase()
                continue
            }
            if (token.contains('/')) {
                val mime = token.lowercase()
                if (MIME_TYPE_REGEX.matches(mime)) {
                    resolved += mime
                }
            }
        }
    }
    return when (resolved.size) {
        0 -> ChooserMimeTypes("*/*", emptyList())
        1 -> ChooserMimeTypes(resolved.first(), emptyList())
        else -> ChooserMimeTypes("*/*", resolved.toList())
    }
}
