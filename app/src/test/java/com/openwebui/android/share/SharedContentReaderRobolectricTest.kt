package com.openwebui.android.share

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.test.core.app.ApplicationProvider
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.function.Supplier
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.fakes.RoboCursor

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class SharedContentReaderRobolectricTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val cacheDir = File(context.cacheDir, "share-reader-test-${System.nanoTime()}")

    @After
    fun tearDown() {
        cacheDir.deleteRecursively()
    }

    private fun uri(path: String) = Uri.parse("content://com.openwebui.test/$path")

    private fun attachment(uri: Uri, mime: String = "text/plain", name: String? = "notes.txt") =
        SharedContent.Attachment(uri.toString(), mime, name)

    private fun shareFiles(): List<File> =
        File(cacheDir, SharedContentReader.SHARE_DIR).listFiles()?.toList().orEmpty()

    @Test
    fun `file uri is rejected before resolver access`() {
        val missing = Uri.fromFile(File(cacheDir, "does-not-exist"))
        val reader = SharedContentReader(context.contentResolver, cacheDir)
        val result = reader.load(SharedContent.Attachment(missing.toString(), "text/plain", "missing.txt"))
        assertEquals(AttachmentLoadResult.Error(SharePayloadParser.UNSUPPORTED_URI), result)
        assertTrue(shareFiles().isEmpty())
    }

    @Test
    fun `missing content stream returns readable error`() {
        val missing = uri("does-not-exist")
        shadowOf(context.contentResolver).registerInputStreamSupplier(
            missing,
            Supplier { throw FileNotFoundException("missing") },
        )
        val reader = SharedContentReader(context.contentResolver, cacheDir)
        val result = reader.load(attachment(missing, name = "missing.txt"))
        assertEquals(AttachmentLoadResult.Error(SharedContentReader.OPEN_ERROR), result)
    }

    @Test
    fun `io exception returns readable error`() {
        val target = uri("io-error")
        shadowOf(context.contentResolver).registerInputStreamSupplier(
            target,
            Supplier { throw IOException("boom") },
        )
        val reader = SharedContentReader(context.contentResolver, cacheDir)
        val result = reader.load(attachment(target))
        assertEquals(AttachmentLoadResult.Error(SharedContentReader.OPEN_ERROR), result)
    }

    @Test
    fun `security exception returns readable error`() {
        val target = uri("security-error")
        shadowOf(context.contentResolver).registerInputStreamSupplier(
            target,
            Supplier { throw SecurityException("denied") },
        )
        val reader = SharedContentReader(context.contentResolver, cacheDir)
        val result = reader.load(attachment(target))
        assertEquals(AttachmentLoadResult.Error(SharedContentReader.OPEN_ERROR), result)
    }

    @Test
    fun `zero byte file is rejected and cache is cleaned`() {
        val target = uri("empty")
        shadowOf(context.contentResolver).registerInputStream(target, ByteArrayInputStream(ByteArray(0)))
        val reader = SharedContentReader(context.contentResolver, cacheDir)
        val result = reader.load(attachment(target))
        assertEquals(AttachmentLoadResult.Error(SharePayloadParser.EMPTY_FILE), result)
        assertTrue(shareFiles().isEmpty())
    }

    @Test
    fun `oversized file is rejected and cache is cleaned`() {
        val target = uri("large")
        shadowOf(context.contentResolver).registerInputStream(
            target,
            ByteArrayInputStream(ByteArray(20)),
        )
        val reader = SharedContentReader(context.contentResolver, cacheDir, sizeLimit = 10)
        val result = reader.load(attachment(target))
        assertEquals(AttachmentLoadResult.Error(SharePayloadParser.FILE_TOO_LARGE), result)
        assertTrue(shareFiles().isEmpty())
    }

    @Test
    fun `valid file returns bytes and prunes old cached copies`() {
        val now = 1_000_000_000L
        val old = File(File(cacheDir, SharedContentReader.SHARE_DIR).apply { mkdirs() }, "old")
        old.writeText("old")
        old.setLastModified(now - SharedContentReader.MAX_CACHE_AGE_MILLIS - 1)
        val target = uri("valid")
        shadowOf(context.contentResolver).registerInputStream(
            target,
            ByteArrayInputStream("hello".toByteArray()),
        )

        val reader = SharedContentReader(context.contentResolver, cacheDir, nowMillis = { now })
        val result = reader.load(attachment(target, mime = "text/plain", name = "hint.txt"))
        val ok = result as AttachmentLoadResult.Ok
        assertEquals("hint.txt", ok.fileName)
        assertEquals("text/plain", ok.mimeType)
        assertArrayEquals("hello".toByteArray(), ok.bytes)
        assertFalse(old.exists())
        assertEquals(1, shareFiles().size)
    }

    @Test
    fun `describe reads display name and size from openable columns`() {
        val target = uri("described")
        val cursor = RoboCursor().apply {
            setColumnNames(listOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE))
            setResults(arrayOf(arrayOf("quarterly report.pdf", 4096L)))
        }
        shadowOf(context.contentResolver).setCursor(target, cursor)
        val reader = SharedContentReader(context.contentResolver, cacheDir)

        val preview = reader.describe(attachment(target, mime = "application/pdf", name = "hint.pdf"))

        assertEquals("quarterly report.pdf", preview.fileName)
        assertEquals("application/pdf", preview.mimeType)
        assertEquals(4096L, preview.sizeBytes)
    }

    @Test
    fun `describe falls back to hint or uri last segment with unknown size`() {
        val reader = SharedContentReader(context.contentResolver, cacheDir)

        val withHint = reader.describe(
            attachment(uri("folder/report.pdf"), mime = "application/pdf", name = "hint.pdf"),
        )
        assertEquals("hint.pdf", withHint.fileName)
        assertEquals("application/pdf", withHint.mimeType)
        assertNull(withHint.sizeBytes)

        val withoutHint = reader.describe(
            SharedContent.Attachment(uri("folder/photo.png").toString(), "image/png", null),
        )
        assertEquals("photo.png", withoutHint.fileName)
        assertEquals("image/png", withoutHint.mimeType)
        assertNull(withoutHint.sizeBytes)
    }

    @Test
    fun `describe rejects non-content uri without querying and uses fallback`() {
        val reader = SharedContentReader(context.contentResolver, cacheDir)
        val preview = reader.describe(
            SharedContent.Attachment("file:///data/data/com.openwebui.android/secret.pdf", "application/pdf", null),
        )
        assertEquals("secret.pdf", preview.fileName)
        assertEquals("application/pdf", preview.mimeType)
        assertNull(preview.sizeBytes)
    }
}
