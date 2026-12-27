package com.openwebui.android.share

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SharePayloadTest {
    @Test
    fun `send plain text is parsed as non-link text`() {
        val result = SharePayloadParser.parse(
            action = SharePayloadParser.ACTION_SEND,
            mimeType = "text/plain",
            text = "  Hello from another app  ",
        )
        val payload = (result as ShareParseResult.Valid).payload
        val content = payload.content as SharedContent.Text
        assertEquals("Hello from another app", content.text)
        assertFalse(content.isLink)
    }

    @Test
    fun `send link is flagged as link`() {
        val link = "https://example.com/path?q=1"
        val result = SharePayloadParser.parse(
            action = SharePayloadParser.ACTION_SEND,
            mimeType = "text/plain",
            text = link,
        )
        val content = (result as ShareParseResult.Valid).payload.content as SharedContent.Text
        assertEquals(link, content.text)
        assertTrue(content.isLink)
    }

    @Test
    fun `text containing a link plus words is not a single link`() {
        val result = SharePayloadParser.parse(
            action = SharePayloadParser.ACTION_SEND,
            mimeType = "text/plain",
            text = "Read https://example.com later",
        )
        val content = (result as ShareParseResult.Valid).payload.content as SharedContent.Text
        assertFalse(content.isLink)
    }

    @Test
    fun `isLink handles schemes and whitespace`() {
        assertTrue(SharePayloadParser.isLink("http://localhost:8080"))
        assertTrue(SharePayloadParser.isLink("HTTPS://Example.com"))
        assertFalse(SharePayloadParser.isLink("example.com"))
        assertFalse(SharePayloadParser.isLink("https://example.com two words"))
        assertFalse(SharePayloadParser.isLink(""))
    }

    @Test
    fun `send image with subject and text becomes attachment with caption`() {
        val result = SharePayloadParser.parse(
            action = SharePayloadParser.ACTION_SEND,
            mimeType = "image/png",
            text = "Look at this",
            streamUri = "content://media/external/images/1",
            subject = "photo.png",
        )
        val payload = (result as ShareParseResult.Valid).payload
        val attachment = payload.content as SharedContent.Attachment
        assertEquals("content://media/external/images/1", attachment.uriString)
        assertEquals("image/png", attachment.mimeType)
        assertEquals("photo.png", attachment.displayName)
        assertEquals("Look at this", payload.text)
    }

    @Test
    fun `send pdf becomes attachment without caption`() {
        val result = SharePayloadParser.parse(
            action = SharePayloadParser.ACTION_SEND,
            mimeType = "application/pdf",
            text = "   ",
            streamUri = "content://downloads/42",
        )
        val payload = (result as ShareParseResult.Valid).payload
        val attachment = payload.content as SharedContent.Attachment
        assertEquals("application/pdf", attachment.mimeType)
        assertEquals(null, attachment.displayName)
        assertEquals(null, payload.text)
    }

    @Test
    fun `document mime types are supported`() {
        val supported = listOf(
            "application/msword",
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            "application/vnd.ms-excel",
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
            "application/vnd.ms-powerpoint",
            "application/vnd.openxmlformats-officedocument.presentationml.presentation",
            "text/csv",
            "text/markdown",
            "application/rtf",
        )
        supported.forEach { mime ->
            val result = SharePayloadParser.parse(
                action = SharePayloadParser.ACTION_SEND,
                mimeType = mime,
                streamUri = "content://docs/1",
            )
            assertTrue(mime, result is ShareParseResult.Valid)
            assertEquals(mime, (result as ShareParseResult.Valid).payload.content.let {
                (it as SharedContent.Attachment).mimeType
            })
        }
    }

    @Test
    fun `mime type parameters and case are normalized`() {
        val result = SharePayloadParser.parse(
            action = SharePayloadParser.ACTION_SEND,
            mimeType = "Image/PNG; charset=binary",
            streamUri = "content://media/1",
        )
        val attachment = (result as ShareParseResult.Valid).payload.content as SharedContent.Attachment
        assertEquals("image/png", attachment.mimeType)
    }

    @Test
    fun `process text uses selected text`() {
        val result = SharePayloadParser.parse(
            action = SharePayloadParser.ACTION_PROCESS_TEXT,
            mimeType = "text/plain",
            processText = "Selected words",
        )
        val content = (result as ShareParseResult.Valid).payload.content as SharedContent.Text
        assertEquals("Selected words", content.text)
    }

    @Test
    fun `empty text is rejected`() {
        val result = SharePayloadParser.parse(
            action = SharePayloadParser.ACTION_SEND,
            mimeType = "text/plain",
            text = "   ",
        )
        val invalid = result as ShareParseResult.Invalid
        assertTrue(invalid.message.isNotBlank())
    }

    @Test
    fun `empty process text is rejected`() {
        val result = SharePayloadParser.parse(
            action = SharePayloadParser.ACTION_PROCESS_TEXT,
            mimeType = "text/plain",
            processText = "",
        )
        assertTrue(result is ShareParseResult.Invalid)
    }

    @Test
    fun `attachment without stream is rejected`() {
        val result = SharePayloadParser.parse(
            action = SharePayloadParser.ACTION_SEND,
            mimeType = "image/jpeg",
            streamUri = null,
        )
        val invalid = result as ShareParseResult.Invalid
        assertEquals(SharePayloadParser.MISSING_FILE, invalid.message)
    }

    @Test
    fun `unsupported mime type is rejected with readable message`() {
        val result = SharePayloadParser.parse(
            action = SharePayloadParser.ACTION_SEND,
            mimeType = "application/zip",
            streamUri = "content://downloads/1",
        )
        val invalid = result as ShareParseResult.Invalid
        assertEquals(SharePayloadParser.UNSUPPORTED_TYPE, invalid.message)
    }

    @Test
    fun `null mime type is unsupported`() {
        val result = SharePayloadParser.parse(
            action = SharePayloadParser.ACTION_SEND,
            mimeType = null,
            streamUri = "content://downloads/1",
        )
        assertTrue(result is ShareParseResult.Invalid)
    }

    @Test
    fun `oversized attachment is rejected`() {
        val result = SharePayloadParser.parse(
            action = SharePayloadParser.ACTION_SEND,
            mimeType = "application/pdf",
            streamUri = "content://downloads/1",
            streamSize = SharePayloadParser.MAX_ATTACHMENT_BYTES + 1,
        )
        val invalid = result as ShareParseResult.Invalid
        assertEquals(SharePayloadParser.FILE_TOO_LARGE, invalid.message)
        assertTrue(invalid.message.contains("25 MB"))
    }

    @Test
    fun `attachment at size limit is allowed`() {
        val result = SharePayloadParser.parse(
            action = SharePayloadParser.ACTION_SEND,
            mimeType = "application/pdf",
            streamUri = "content://downloads/1",
            streamSize = SharePayloadParser.MAX_ATTACHMENT_BYTES,
        )
        assertTrue(result is ShareParseResult.Valid)
    }

    @Test
    fun `unknown action is rejected`() {
        val result = SharePayloadParser.parse(
            action = "android.intent.action.VIEW",
            mimeType = "text/plain",
            text = "hello",
        )
        assertTrue(result is ShareParseResult.Invalid)
    }

    @Test
    fun `text plain with stream and empty text becomes attachment`() {
        val result = SharePayloadParser.parse(
            action = SharePayloadParser.ACTION_SEND,
            mimeType = "text/plain",
            text = "   ",
            streamUri = "content://files/notes.txt",
            subject = "notes.txt",
        )
        val payload = (result as ShareParseResult.Valid).payload
        val attachment = payload.content as SharedContent.Attachment
        assertEquals("content://files/notes.txt", attachment.uriString)
        assertEquals("text/plain", attachment.mimeType)
        assertEquals("notes.txt", attachment.displayName)
        assertEquals(null, payload.text)
    }

    @Test
    fun `text plain with stream keeps caption`() {
        val result = SharePayloadParser.parse(
            action = SharePayloadParser.ACTION_SEND,
            mimeType = "Text/Plain; charset=utf-8",
            text = "  Please summarize  ",
            streamUri = "content://files/notes.txt",
        )
        val payload = (result as ShareParseResult.Valid).payload
        val attachment = payload.content as SharedContent.Attachment
        assertEquals("text/plain", attachment.mimeType)
        assertEquals("content://files/notes.txt", attachment.uriString)
        assertEquals("Please summarize", payload.text)
    }

    @Test
    fun `text plain without stream still parses as text`() {
        val result = SharePayloadParser.parse(
            action = SharePayloadParser.ACTION_SEND,
            mimeType = "text/plain",
            text = "hello",
            streamUri = "   ",
        )
        val content = (result as ShareParseResult.Valid).payload.content as SharedContent.Text
        assertEquals("hello", content.text)
    }

    @Test
    fun `text plain with oversized stream is rejected`() {
        val result = SharePayloadParser.parse(
            action = SharePayloadParser.ACTION_SEND,
            mimeType = "text/plain",
            streamUri = "content://files/big.txt",
            streamSize = SharePayloadParser.MAX_ATTACHMENT_BYTES + 1,
        )
        val invalid = result as ShareParseResult.Invalid
        assertEquals(SharePayloadParser.FILE_TOO_LARGE, invalid.message)
    }

    @Test
    fun `unsupported type with stream and text is still rejected`() {
        val result = SharePayloadParser.parse(
            action = SharePayloadParser.ACTION_SEND,
            mimeType = "application/zip",
            text = "some text",
            streamUri = "content://downloads/1",
        )
        val invalid = result as ShareParseResult.Invalid
        assertEquals(SharePayloadParser.UNSUPPORTED_TYPE, invalid.message)
    }

    @Test
    fun `file stream uri is rejected`() {
        val result = SharePayloadParser.parse(
            action = SharePayloadParser.ACTION_SEND,
            mimeType = "text/plain",
            streamUri = "file:///data/data/com.openwebui.android/shared_prefs/secret.xml",
            subject = "secret.xml",
        )
        assertEquals(ShareParseResult.Invalid(SharePayloadParser.UNSUPPORTED_URI), result)
    }

    @Test
    fun `android resource stream uri is rejected`() {
        val result = SharePayloadParser.parse(
            action = SharePayloadParser.ACTION_SEND,
            mimeType = "image/png",
            streamUri = "android.resource://com.openwebui.android/drawable/icon",
        )
        assertEquals(ShareParseResult.Invalid(SharePayloadParser.UNSUPPORTED_URI), result)
    }

    @Test
    fun `stream uri without scheme is rejected`() {
        val result = SharePayloadParser.parse(
            action = SharePayloadParser.ACTION_SEND,
            mimeType = "application/pdf",
            streamUri = "/data/data/com.openwebui.android/files/report.pdf",
        )
        assertEquals(ShareParseResult.Invalid(SharePayloadParser.UNSUPPORTED_URI), result)
    }

    @Test
    fun `malformed stream uri is rejected`() {
        val result = SharePayloadParser.parse(
            action = SharePayloadParser.ACTION_SEND,
            mimeType = "application/pdf",
            streamUri = "content://bad authority/file.pdf",
        )
        assertEquals(ShareParseResult.Invalid(SharePayloadParser.UNSUPPORTED_URI), result)
    }

    @Test
    fun `content uri with any case is allowed`() {
        assertTrue(SharePayloadParser.isContentUri("content://media/external/images/1"))
        assertTrue(SharePayloadParser.isContentUri("CONTENT://docs/1"))
        assertFalse(SharePayloadParser.isContentUri("file:///tmp/a"))
        assertFalse(SharePayloadParser.isContentUri("content:missing-authority"))
        assertFalse(SharePayloadParser.isContentUri("content://"))
        assertFalse(SharePayloadParser.isContentUri(""))
        assertFalse(SharePayloadParser.isContentUri(null))
        val result = SharePayloadParser.parse(
            action = SharePayloadParser.ACTION_SEND,
            mimeType = "text/plain",
            streamUri = "CONTENT://docs/1",
        )
        assertTrue(result is ShareParseResult.Valid)
    }

    @Test
    fun `early size validation uses existing messages`() {
        assertEquals(null, validateAttachmentSize(null))
        assertEquals(null, validateAttachmentSize(1L))
        assertEquals(null, validateAttachmentSize(SharePayloadParser.MAX_ATTACHMENT_BYTES))
        assertEquals(SharePayloadParser.EMPTY_FILE, validateAttachmentSize(0L))
        assertEquals(
            SharePayloadParser.FILE_TOO_LARGE,
            validateAttachmentSize(SharePayloadParser.MAX_ATTACHMENT_BYTES + 1),
        )
    }

    @Test
    fun `attachment preview details combine mime and human readable size`() {
        assertEquals("12 B", formatFileSize(12L))
        assertEquals("1.5 KB", formatFileSize(1536L))
        assertEquals("1.0 MB", formatFileSize(1024L * 1024L))
        assertEquals("2.5 MB", formatFileSize(2_621_440L))
        assertEquals(
            "application/pdf · 1.5 KB",
            attachmentPreviewDetails(AttachmentPreview("report.pdf", "application/pdf", 1536L)),
        )
        assertEquals(
            "image/png",
            attachmentPreviewDetails(AttachmentPreview("photo.png", "image/png", null)),
        )
        assertEquals("report.pdf", fallbackAttachmentFileName("content://docs/report.pdf", "report.pdf"))
        assertEquals("report.pdf", fallbackAttachmentFileName("content://docs/report.pdf", null))
        assertEquals("attachment", fallbackAttachmentFileName("content://docs/", null))
    }
}
