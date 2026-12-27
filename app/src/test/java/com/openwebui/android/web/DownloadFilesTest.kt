package com.openwebui.android.web

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class DownloadFilesTest {
    @Test
    fun sanitizeFilenameStripsPathsAndReservedCharacters() {
        assertEquals("report.json", sanitizeDownloadFilename("report.json"))
        assertEquals("report.json", sanitizeDownloadFilename("dir/sub/report.json"))
        assertEquals("report.json", sanitizeDownloadFilename("dir\\sub\\report.json"))
        assertEquals("evil_name_.txt", sanitizeDownloadFilename("..\\..\\evil\u0000name?.txt"))
        assertEquals("a_b_c__.txt", sanitizeDownloadFilename("a:b<c>|.txt"))
        assertEquals("download", sanitizeDownloadFilename(null))
        assertEquals("download", sanitizeDownloadFilename("   "))
        assertEquals("download", sanitizeDownloadFilename(".."))
        assertEquals("download", sanitizeDownloadFilename("."))
        assertEquals("fallback.bin", sanitizeDownloadFilename("", "fallback.bin"))
    }

    @Test
    fun sanitizeFilenameCapsLengthButKeepsShortExtension() {
        val longName = "a".repeat(200) + ".json"
        val sanitized = sanitizeDownloadFilename(longName)
        assertEquals(128, sanitized.length)
        assertTrue(sanitized.endsWith(".json"))
    }

    @Test
    fun uniqueDisplayNameInsertsCounterBeforeExtension() {
        assertEquals(
            "report.pdf",
            uniqueDownloadDisplayName("report.pdf", emptySet()),
        )
        assertEquals(
            "report (1).pdf",
            uniqueDownloadDisplayName("report.pdf", setOf("report.pdf")),
        )
        assertEquals(
            "report (2).pdf",
            uniqueDownloadDisplayName("report.pdf", setOf("report.pdf", "report (1).pdf")),
        )
        assertEquals(
            "report (1).pdf",
            uniqueDownloadDisplayName("report.pdf", setOf("REPORT.PDF")),
        )
        assertEquals(
            "archive (1)",
            uniqueDownloadDisplayName("archive", setOf("archive")),
        )
        assertEquals(
            "download (1)",
            uniqueDownloadDisplayName("", setOf("download")),
        )
    }

    @Test
    fun normalizesMimeTypes() {
        assertEquals("application/json", normalizeDownloadMimeType("Application/JSON; charset=utf-8"))
        assertEquals("image/png", normalizeDownloadMimeType("  image/png "))
        assertEquals("application/octet-stream", normalizeDownloadMimeType(null))
        assertEquals("application/octet-stream", normalizeDownloadMimeType(""))
        assertEquals("application/octet-stream", normalizeDownloadMimeType("not-a-mime"))
        assertEquals("application/octet-stream", normalizeDownloadMimeType("text/plain bad"))
    }

    @Test
    fun parsesSaveDownloadAndSanitizesMetadata() {
        val data = "hello blob".toByteArray()
        val encoded = Base64.getEncoder().encodeToString(data)
        val parsed = parseSaveDownload(
            "../exports/chat-export.json",
            "Application/JSON; charset=utf-8",
            encoded,
        )
        assertEquals("chat-export.json", parsed?.filename)
        assertEquals("application/json", parsed?.mimeType)
        assertArrayEquals(data, parsed?.data)

        val defaulted = parseSaveDownload(null, null, encoded)
        assertEquals("download", defaulted?.filename)
        assertEquals("application/octet-stream", defaulted?.mimeType)
    }

    @Test
    fun rejectsInvalidEmptyAndOversizedSaveDownloadData() {
        val threeBytes = Base64.getEncoder().encodeToString(byteArrayOf(1, 2, 3))
        assertNull(parseSaveDownload("a.bin", "application/octet-stream", null))
        assertNull(parseSaveDownload("a.bin", "application/octet-stream", ""))
        assertNull(parseSaveDownload("a.bin", "application/octet-stream", "!!!"))
        assertNull(parseSaveDownload("a.bin", "application/octet-stream", threeBytes, maxBytes = 2))
        assertEquals(
            3,
            parseSaveDownload("a.bin", null, threeBytes, maxBytes = 3)?.data?.size,
        )

        val fourBytes = Base64.getEncoder().encodeToString(byteArrayOf(1, 2, 3, 4))
        // Base64 length exceeds the encoded cap for 3 bytes, so it is rejected before decoding.
        assertNull(parseSaveDownload("a.bin", null, fourBytes, maxBytes = 3))
        assertNull(parseSaveDownload("a.bin", null, threeBytes, maxBytes = 0))
    }
}
