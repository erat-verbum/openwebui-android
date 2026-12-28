package com.openwebui.android.web

import android.content.ContentProvider
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.content.Intent
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.Environment
import android.provider.MediaStore
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.util.function.Supplier

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class DownloadSaverRobolectricTest {
    class FakeDownloadsProvider : ContentProvider() {
        override fun onCreate(): Boolean = true

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): Cursor {
            val sought = selectionArgs?.firstOrNull()
            val column = projection?.firstOrNull() ?: MediaStore.Downloads.DISPLAY_NAME
            val cursor = MatrixCursor(arrayOf(column))
            for (values in rows.values) {
                val name = values.getAsString(MediaStore.Downloads.DISPLAY_NAME)
                if (sought == null || name == sought) {
                    cursor.addRow(arrayOf(name))
                }
            }
            return cursor
        }

        override fun getType(uri: Uri): String? = "application/octet-stream"

        override fun insert(uri: Uri, values: ContentValues?): Uri? {
            val id = nextId++
            val rowUri = ContentUris.withAppendedId(uri, id.toLong())
            rows[rowUri] = ContentValues(values)
            return rowUri
        }

        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int {
            return if (rows.remove(uri) != null) 1 else 0
        }

        override fun update(
            uri: Uri,
            values: ContentValues?,
            selection: String?,
            selectionArgs: Array<out String>?,
        ): Int {
            val row = rows[uri] ?: return 0
            if (values != null) row.putAll(values)
            return 1
        }

        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
            val file = fileFor(uri)
            val flags = ParcelFileDescriptor.MODE_CREATE or
                ParcelFileDescriptor.MODE_READ_WRITE or
                ParcelFileDescriptor.MODE_TRUNCATE
            return ParcelFileDescriptor.open(file, flags)
        }

        fun fileFor(uri: Uri): File =
            File(context!!.cacheDir, "download-${uri.lastPathSegment}.bin")

        companion object {
            val rows = LinkedHashMap<Uri, ContentValues>()
            var nextId = 1

            fun reset() {
                rows.clear()
                nextId = 1
            }
        }
    }

    private lateinit var provider: FakeDownloadsProvider
    private lateinit var context: Context

    @Before
    fun setUp() {
        FakeDownloadsProvider.reset()
        context = ApplicationProvider.getApplicationContext()
        provider = Robolectric.setupContentProvider(
            FakeDownloadsProvider::class.java,
            MediaStore.AUTHORITY,
        )
    }

    @Test
    fun savesToDownloadsWithPendingStateAndMimeType() {
        val saver = DownloadSaver(context)
        val data = "exported content".toByteArray()

        val savedUri = saver.save("../chat-export.json", "application/json; charset=utf-8", data)
        assertNotNull(savedUri)

        assertEquals(1, FakeDownloadsProvider.rows.size)
        val (uri, values) = FakeDownloadsProvider.rows.entries.single()
        assertEquals(uri, savedUri)
        assertEquals("chat-export.json", values.getAsString(MediaStore.Downloads.DISPLAY_NAME))
        assertEquals("application/json", values.getAsString(MediaStore.Downloads.MIME_TYPE))
        assertEquals(
            Environment.DIRECTORY_DOWNLOADS,
            values.getAsString(MediaStore.Downloads.RELATIVE_PATH),
        )
        assertEquals(0, values.getAsInteger(MediaStore.Downloads.IS_PENDING))
        assertArrayEquals(data, provider.fileFor(uri).readBytes())
    }

    @Test
    fun choosesUniqueDisplayNameOnCollision() {
        val saver = DownloadSaver(context)

        assertNotNull(saver.save("report.pdf", "application/pdf", "one".toByteArray()))
        assertNotNull(saver.save("report.pdf", "application/pdf", "two".toByteArray()))

        val names = FakeDownloadsProvider.rows.values
            .map { it.getAsString(MediaStore.Downloads.DISPLAY_NAME) }
        assertEquals(listOf("report.pdf", "report (1).pdf"), names)
    }

    @Test
    fun deletesPendingRowWhenWritingFails() {
        val saver = DownloadSaver(context)
        val firstRowUri = ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, 1L)
        Shadows.shadowOf(context.contentResolver).registerOutputStreamSupplier(
            firstRowUri,
            Supplier { throw IOException("disk full") },
        )

        assertNull(saver.save("report.pdf", "application/pdf", "data".toByteArray()))
        assertTrue(FakeDownloadsProvider.rows.isEmpty())
    }

    @Test
    fun openIntentViewsSavedUriWithReadGrantAndNormalizedMime() {
        val uri = Uri.parse("content://media/external/downloads/42")
        val intent = openDownloadedFileIntent(uri, "application/pdf; charset=binary")

        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals(uri, intent.data)
        assertEquals("application/pdf", intent.type)
        assertTrue(intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)

        val fallback = openDownloadedFileIntent(uri, null)
        assertEquals("application/octet-stream", fallback.type)
    }

    @Test
    fun rejectsDataOverSizeCap() {
        val saver = DownloadSaver(context)
        val data = ByteArray(MAX_SAVED_DOWNLOAD_BYTES + 1)

        assertNull(saver.save("huge.bin", "application/octet-stream", data))
        assertTrue(FakeDownloadsProvider.rows.isEmpty())
    }
}
