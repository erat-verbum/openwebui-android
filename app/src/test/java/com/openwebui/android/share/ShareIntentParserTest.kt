package com.openwebui.android.share

import android.content.Intent
import android.net.Uri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class ShareIntentParserTest {
    @Test
    fun `null intent is invalid`() {
        val result = ShareIntentParser.parse(null)
        assertEquals(ShareParseResult.Invalid(SharePayloadParser.NOTHING_TO_SHARE), result)
    }

    @Test
    fun `action send text parses as text`() {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, "  hello from another app  ")
        }

        val payload = (ShareIntentParser.parse(intent) as ShareParseResult.Valid).payload
        val content = payload.content as SharedContent.Text
        assertEquals("hello from another app", content.text)
        assertEquals(null, payload.text)
    }

    @Test
    fun `action send stream parses as attachment with caption`() {
        val stream = Uri.parse("content://media/external/images/1")
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "image/png"
            putExtra(Intent.EXTRA_STREAM, stream)
            putExtra(Intent.EXTRA_TEXT, "Look at this")
            putExtra(Intent.EXTRA_SUBJECT, "photo.png")
        }

        val payload = (ShareIntentParser.parse(intent) as ShareParseResult.Valid).payload
        val attachment = payload.content as SharedContent.Attachment
        assertEquals(stream.toString(), attachment.uriString)
        assertEquals("image/png", attachment.mimeType)
        assertEquals("photo.png", attachment.displayName)
        assertEquals("Look at this", payload.text)
    }

    @Test
    fun `action send text plain with stream parses as attachment`() {
        val stream = Uri.parse("content://files/notes.txt")
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, stream)
            putExtra(Intent.EXTRA_SUBJECT, "notes.txt")
        }

        val payload = (ShareIntentParser.parse(intent) as ShareParseResult.Valid).payload
        val attachment = payload.content as SharedContent.Attachment
        assertEquals(stream.toString(), attachment.uriString)
        assertEquals("text/plain", attachment.mimeType)
        assertEquals("notes.txt", attachment.displayName)
    }

    @Test
    fun `malformed stream extra is treated as invalid instead of crashing`() {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "application/pdf"
            putExtra(Intent.EXTRA_STREAM, "not a uri")
            putExtra(Intent.EXTRA_TEXT, "caption")
        }
        assertEquals(
            ShareParseResult.Invalid(SharePayloadParser.MISSING_FILE),
            ShareIntentParser.parse(intent),
        )
    }

    @Test
    fun `action process text parses selected text`() {
        val intent = Intent(Intent.ACTION_PROCESS_TEXT).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_PROCESS_TEXT, "Selected words")
        }

        val payload = (ShareIntentParser.parse(intent) as ShareParseResult.Valid).payload
        val content = payload.content as SharedContent.Text
        assertEquals("Selected words", content.text)
    }

    @Test
    fun `unsupported action is invalid`() {
        val intent = Intent(Intent.ACTION_VIEW).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, "hello")
        }
        assertTrue(ShareIntentParser.parse(intent) is ShareParseResult.Invalid)
    }

    @Test
    fun `file uri stream is rejected before attachment parsing`() {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "application/pdf"
            putExtra(Intent.EXTRA_STREAM, Uri.parse("file:///data/data/com.openwebui.android/files/secret.pdf"))
            putExtra(Intent.EXTRA_SUBJECT, "secret.pdf")
        }
        assertEquals(
            ShareParseResult.Invalid(SharePayloadParser.UNSUPPORTED_URI),
            ShareIntentParser.parse(intent),
        )
    }

    @Test
    fun `content uri stream still parses`() {
        val stream = Uri.parse("content://docs/report.pdf")
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "application/pdf"
            putExtra(Intent.EXTRA_STREAM, stream)
        }
        val payload = (ShareIntentParser.parse(intent) as ShareParseResult.Valid).payload
        assertEquals(stream.toString(), (payload.content as SharedContent.Attachment).uriString)
    }
}
