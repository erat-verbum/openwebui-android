package com.openwebui.android.web

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import java.io.IOException

internal const val MAX_SAVED_DOWNLOAD_BYTES = 50 * 1024 * 1024

/** Makes an untrusted download filename safe for MediaStore and strips any path components. */
internal fun sanitizeDownloadFilename(raw: String?, fallback: String = "download"): String {
    var name = raw?.trim().orEmpty()
    name = name.substringAfterLast('/').substringAfterLast('\\')
    name = name.replace(Regex("""[\u0000-\u001F\u007F<>:"/\\|?*]"""), "_")
    name = name.trim().trimEnd('.', ' ')
    if (name.isEmpty() || name == "." || name == "..") return fallback
    if (name.length > 128) {
        val dot = name.lastIndexOf('.')
        name = if (dot > 0 && name.length - dot <= 16) {
            name.take(128 - (name.length - dot)) + name.substring(dot)
        } else {
            name.take(128)
        }
        name = name.trim().trimEnd('.', ' ')
    }
    return name.ifEmpty { fallback }
}

/** Returns [desired] if unused, otherwise inserts " (n)" before the extension until unique. */
internal fun uniqueDownloadDisplayName(desired: String, existing: Set<String>): String {
    val safe = sanitizeDownloadFilename(desired)
    fun taken(candidate: String): Boolean = existing.any { it.equals(candidate, ignoreCase = true) }
    if (!taken(safe)) return safe
    val dot = safe.lastIndexOf('.')
    val base = if (dot > 0) safe.substring(0, dot) else safe
    val extension = if (dot > 0) safe.substring(dot) else ""
    var index = 1
    while (true) {
        val candidate = "$base ($index)$extension"
        if (!taken(candidate)) return candidate
        index++
    }
}

/** Writes blob/data downloads to the public Downloads collection (API 29+). */
internal class DownloadSaver(private val context: Context) {
    fun save(rawFilename: String?, rawMimeType: String?, data: ByteArray): Uri? {
        if (data.size > MAX_SAVED_DOWNLOAD_BYTES) return null
        val desired = sanitizeDownloadFilename(rawFilename)
        val mimeType = normalizeDownloadMimeType(rawMimeType)
        val resolver = context.contentResolver
        return try {
            val displayName = chooseUniqueDisplayName(resolver, desired)
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, displayName)
                put(MediaStore.Downloads.MIME_TYPE, mimeType)
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: return null
            try {
                val stream = resolver.openOutputStream(uri)
                    ?: throw IOException("Unable to open download output stream")
                stream.use { it.write(data) }
                val done = ContentValues().apply {
                    put(MediaStore.Downloads.IS_PENDING, 0)
                }
                resolver.update(uri, done, null, null)
                uri
            } catch (_: Throwable) {
                try {
                    resolver.delete(uri, null, null)
                } catch (_: Throwable) {
                }
                null
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun chooseUniqueDisplayName(resolver: ContentResolver, desired: String): String {
        val existing = mutableSetOf<String>()
        var candidate = uniqueDownloadDisplayName(desired, existing)
        var guard = 0
        while (displayNameExists(resolver, candidate) && guard++ < 1000) {
            existing += candidate
            candidate = uniqueDownloadDisplayName(desired, existing)
        }
        return candidate
    }

    private fun displayNameExists(resolver: ContentResolver, displayName: String): Boolean {
        val collection: Uri = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        return try {
            resolver.query(
                collection,
                arrayOf(MediaStore.Downloads.DISPLAY_NAME),
                "${MediaStore.Downloads.DISPLAY_NAME}=?",
                arrayOf(displayName),
                null,
            )?.use { cursor -> cursor.moveToFirst() } ?: false
        } catch (_: Throwable) {
            false
        }
    }
}

/** Launches a saved download in whatever viewer/editor the system has for its MIME type. */
internal fun openDownloadedFileIntent(uri: Uri, mimeType: String?): Intent =
    Intent(Intent.ACTION_VIEW)
        .setDataAndType(uri, normalizeDownloadMimeType(mimeType))
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)

internal fun normalizeDownloadMimeType(raw: String?): String {
    val mime = raw?.substringBefore(';')?.trim()?.lowercase().orEmpty()
    return if (mime.contains('/') && !mime.contains(' ') && !mime.startsWith("/") && !mime.endsWith("/")) {
        mime
    } else {
        "application/octet-stream"
    }
}
