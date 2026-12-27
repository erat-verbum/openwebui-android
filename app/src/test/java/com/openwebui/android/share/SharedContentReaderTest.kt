package com.openwebui.android.share

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class SharedContentReaderTest {
    @Test
    fun `copyWithLimit copies content under the limit`() {
        val input = ByteArrayInputStream("hello".toByteArray())
        val output = ByteArrayOutputStream()
        val result = copyWithLimit(input, output, limit = 10)
        assertEquals(CopyResult.Ok, result)
        assertArrayEquals("hello".toByteArray(), output.toByteArray())
    }

    @Test
    fun `copyWithLimit accepts content exactly at the limit`() {
        val input = ByteArrayInputStream("12345".toByteArray())
        val output = ByteArrayOutputStream()
        val result = copyWithLimit(input, output, limit = 5)
        assertEquals(CopyResult.Ok, result)
        assertArrayEquals("12345".toByteArray(), output.toByteArray())
    }

    @Test
    fun `copyWithLimit rejects content over the limit`() {
        val input = ByteArrayInputStream("123456".toByteArray())
        val output = ByteArrayOutputStream()
        val result = copyWithLimit(input, output, limit = 5)
        assertEquals(CopyResult.TooLarge, result)
    }

    @Test
    fun `copyWithLimit handles empty input`() {
        val output = ByteArrayOutputStream()
        val result = copyWithLimit(ByteArrayInputStream(ByteArray(0)), output, limit = 5)
        assertEquals(CopyResult.Ok, result)
        assertEquals(0, output.size())
    }
}
