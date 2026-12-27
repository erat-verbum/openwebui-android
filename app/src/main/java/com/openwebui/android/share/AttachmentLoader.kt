package com.openwebui.android.share

import java.io.InputStream
import java.io.OutputStream

/** Loads an attachment's bytes for upload and describes it without reading its bytes. */
fun interface AttachmentLoader {
    fun load(attachment: SharedContent.Attachment): AttachmentLoadResult

    fun describe(attachment: SharedContent.Attachment): AttachmentPreview = AttachmentPreview(
        fileName = fallbackAttachmentFileName(attachment.uriString, attachment.displayName),
        mimeType = attachment.mimeType,
        sizeBytes = null,
    )
}

sealed interface AttachmentLoadResult {
    data class Ok(
        val fileName: String,
        val mimeType: String,
        val bytes: ByteArray,
    ) : AttachmentLoadResult

    data class Error(val message: String) : AttachmentLoadResult
}

internal sealed interface CopyResult {
    data object Ok : CopyResult
    data object TooLarge : CopyResult
}

/** Copies [input] to [output], returning [CopyResult.TooLarge] before writing past [limit] bytes. */
internal fun copyWithLimit(input: InputStream, output: OutputStream, limit: Long): CopyResult {
    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
    var total = 0L
    while (true) {
        val read = input.read(buffer)
        if (read < 0) break
        total += read
        if (total > limit) return CopyResult.TooLarge
        output.write(buffer, 0, read)
    }
    return CopyResult.Ok
}
