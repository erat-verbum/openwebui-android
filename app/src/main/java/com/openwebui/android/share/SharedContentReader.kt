package com.openwebui.android.share

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File
import java.io.IOException
import java.util.UUID

/**
 * Streams a shared content Uri into the app cache with a size limit, enforcing the limit while
 * copying (D5). Old cached copies are pruned on each read.
 */
class SharedContentReader(
    private val resolver: ContentResolver,
    private val cacheDir: File,
    private val sizeLimit: Long = SharePayloadParser.MAX_ATTACHMENT_BYTES,
    private val nowMillis: () -> Long = System::currentTimeMillis,
) : AttachmentLoader {

    private val shareDir: File get() = File(cacheDir, SHARE_DIR)

    override fun load(attachment: SharedContent.Attachment): AttachmentLoadResult {
        if (!SharePayloadParser.isContentUri(attachment.uriString)) {
            return AttachmentLoadResult.Error(SharePayloadParser.UNSUPPORTED_URI)
        }
        val uri = Uri.parse(attachment.uriString)
        val description = describe(attachment)
        val mimeType = description.mimeType
        val fileName = description.fileName

        val dir = shareDir
        dir.mkdirs()
        val target = File(dir, UUID.randomUUID().toString())
        try {
            val input = resolver.openInputStream(uri)
                ?: return AttachmentLoadResult.Error(OPEN_ERROR)
            val copyResult = input.use { stream ->
                target.outputStream().use { output ->
                    copyWithLimit(stream, output, sizeLimit)
                }
            }
            if (copyResult == CopyResult.TooLarge) {
                target.delete()
                return AttachmentLoadResult.Error(SharePayloadParser.FILE_TOO_LARGE)
            }
            if (target.length() == 0L) {
                target.delete()
                return AttachmentLoadResult.Error(SharePayloadParser.EMPTY_FILE)
            }
            val bytes = target.readBytes()
            pruneOld(keep = target)
            return AttachmentLoadResult.Ok(fileName, mimeType, bytes)
        } catch (e: IOException) {
            target.delete()
            return AttachmentLoadResult.Error(OPEN_ERROR)
        } catch (e: SecurityException) {
            target.delete()
            return AttachmentLoadResult.Error(OPEN_ERROR)
        }
    }

    override fun describe(attachment: SharedContent.Attachment): AttachmentPreview {
        if (!SharePayloadParser.isContentUri(attachment.uriString)) {
            return AttachmentPreview(
                fileName = fallbackAttachmentFileName(attachment.uriString, attachment.displayName),
                mimeType = attachment.mimeType,
                sizeBytes = null,
            )
        }
        val uri = Uri.parse(attachment.uriString)
        val mimeType = resolveMimeType(uri, attachment.mimeType)
        var queriedName: String? = null
        var sizeBytes: Long? = null
        try {
            resolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null,
            )?.use { cursor ->
                if (!cursor.moveToFirst()) return@use
                val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (nameIndex >= 0 && !cursor.isNull(nameIndex)) {
                    queriedName = cursor.getString(nameIndex)
                }
                val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) {
                    sizeBytes = cursor.getLong(sizeIndex).takeIf { it >= 0L }
                }
            }
        } catch (_: SecurityException) {
        } catch (_: RuntimeException) {
        }
        val uriName = uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
        val raw = queriedName?.trim()?.takeIf { it.isNotEmpty() }
            ?: attachment.displayName?.trim()?.takeIf { it.isNotEmpty() }
            ?: uriName
            ?: "attachment"
        val fileName = raw.substringAfterLast('/').substringAfterLast('\\').ifBlank { "attachment" }
        return AttachmentPreview(fileName = fileName, mimeType = mimeType, sizeBytes = sizeBytes)
    }

    private fun resolveMimeType(uri: Uri, fallback: String): String {
        val resolved = try {
            resolver.getType(uri)?.trim()?.takeIf { it.isNotEmpty() && it != "application/octet-stream" }
        } catch (e: SecurityException) {
            null
        } catch (e: RuntimeException) {
            null
        }
        return resolved ?: fallback
    }

    private fun pruneOld(keep: File?) {
        val cutoff = nowMillis() - MAX_CACHE_AGE_MILLIS
        shareDir.listFiles()?.forEach { file ->
            if (file != keep && file.lastModified() < cutoff) {
                file.delete()
            }
        }
    }

    companion object {
        const val SHARE_DIR = "share"
        const val MAX_CACHE_AGE_MILLIS = 60L * 60L * 1000L
        const val OPEN_ERROR = "Couldn't read the shared file."
    }
}
