package com.openwebui.android.notify

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReplyTextFormatterTest {
    @Test
    fun summariseReplyStripsMarkdownNoise() {
        val markdown = """
            # Heading

            - **Bold** and _italic_ item
            - See [the docs](https://example.com/docs)
            - ![a diagram](https://example.com/image.png)

            ```kotlin
            val answer = 42
            ```

            > quoted text
        """.trimIndent()

        assertEquals(
            "Heading Bold and italic item See the docs a diagram val answer = 42 quoted text",
            ReplyTextFormatter.summariseReply(markdown),
        )
    }

    @Test
    fun summariseReplyUsesUrlWhenLinkTextEmpty() {
        assertEquals(
            "https://example.com",
            ReplyTextFormatter.summariseReply("[ ](https://example.com)"),
        )
    }

    @Test
    fun summariseReplyStripsInlineCodeBackticks() {
        assertEquals("Use the run() function", ReplyTextFormatter.summariseReply("Use the `run()` function"))
    }

    @Test
    fun summariseReplyCollapsesWhitespaceAndNewlines() {
        val raw = "  Hello\n\n   world\t\tagain  "
        assertEquals("Hello world again", ReplyTextFormatter.summariseReply(raw))
    }

    @Test
    fun summariseReplyFallsBackWhenEmptyOrBlankOrOnlyMarkdown() {
        assertEquals("Your reply is ready.", ReplyTextFormatter.summariseReply(null))
        assertEquals("Your reply is ready.", ReplyTextFormatter.summariseReply(""))
        assertEquals("Your reply is ready.", ReplyTextFormatter.summariseReply(" \n\t "))
        assertEquals("Your reply is ready.", ReplyTextFormatter.summariseReply("###\n- **  **"))
    }

    @Test
    fun summariseReplyTruncatesAtWordBoundaryWithinLimit() {
        val text = "one two three four five six seven eight nine ten"
        val result = ReplyTextFormatter.summariseReply(text, maxChars = 20)

        assertTrue(result.length <= 20)
        assertTrue(result.endsWith("…"))
        assertEquals("one two three four…", result)
    }

    @Test
    fun summariseReplyHardCutsWhenThereAreNoSpaces() {
        val result = ReplyTextFormatter.summariseReply("abcdefghijklmnopqrstuvwxyz", maxChars = 10)

        assertEquals(10, result.length)
        assertTrue(result.endsWith("…"))
        assertEquals("abcdefghi…", result)
    }

    @Test
    fun summariseReplyDoesNotTruncateTextWithinLimit() {
        assertEquals("Short reply", ReplyTextFormatter.summariseReply("Short reply", maxChars = 11))
        assertEquals("Short reply", ReplyTextFormatter.summariseReply("Short reply", maxChars = 50))
    }

    @Test
    fun summariseReplyHandlesTinyLimits() {
        assertEquals("", ReplyTextFormatter.summariseReply("hello", maxChars = 0))
        assertEquals("…", ReplyTextFormatter.summariseReply("hello", maxChars = 1))
        assertEquals(2, ReplyTextFormatter.summariseReply("hello", maxChars = 2).length)
    }

    @Test
    fun summariseErrorFormatsAndTruncates() {
        assertEquals("The reply failed.", ReplyTextFormatter.summariseError(null))
        assertEquals("The reply failed.", ReplyTextFormatter.summariseError("   \n "))
        assertEquals("Reply failed: server error", ReplyTextFormatter.summariseError("  server \n error "))
    }

    @Test
    fun summariseErrorRespectsMaxLength() {
        val result = ReplyTextFormatter.summariseError("something went very wrong on the server", maxChars = 20)
        assertTrue(result.length <= 20)
        assertTrue(result.startsWith("Reply failed: "))
        assertTrue(result.endsWith("…"))
    }

    @Test
    fun notificationTitleTrimsOrFallsBack() {
        assertEquals("New chat", ReplyTextFormatter.notificationTitle(null))
        assertEquals("New chat", ReplyTextFormatter.notificationTitle(""))
        assertEquals("New chat", ReplyTextFormatter.notificationTitle("   "))
        assertEquals("My chat", ReplyTextFormatter.notificationTitle("  My chat  "))
        assertEquals("My chat", ReplyTextFormatter.notificationTitle("My chat / Open WebUI"))
        assertEquals("New chat", ReplyTextFormatter.notificationTitle("Open WebUI"))
    }

    @Test
    fun summariesRespectDefaultLengthLimit() {
        val longText = (1..100).joinToString(" ") { "word$it" }
        assertTrue(ReplyTextFormatter.summariseReply(longText).length <= 180)
        assertTrue(ReplyTextFormatter.summariseError(longText).length <= 180)
    }

    @Test
    fun summariseReplyDoesNotLeaveUnpairedHighSurrogateWhenCuttingEmoji() {
        val result = ReplyTextFormatter.summariseReply("abc\uD83D\uDE00def", maxChars = 5)

        assertEquals("abc…", result)
        assertWellFormedUtf16(result)
        assertTrue(result.length <= 5)
    }

    @Test
    fun summariseReplyKeepsWholeEmojiWhenItFitsBeforeEllipsis() {
        val result = ReplyTextFormatter.summariseReply("ab\uD83D\uDE00cdef", maxChars = 5)

        assertEquals("ab\uD83D\uDE00…", result)
        assertWellFormedUtf16(result)
        assertEquals(5, result.length)
    }

    @Test
    fun summariseReplyTruncatingEmojiOnlyTextStaysWellFormed() {
        val emoji = "\uD83D\uDE00"
        val text = emoji.repeat(10)
        val result = ReplyTextFormatter.summariseReply(text, maxChars = 6)

        assertTrue(result.length <= 6)
        assertTrue(result.endsWith("…"))
        assertWellFormedUtf16(result)
    }

    @Test
    fun summariseErrorRespectsUnicodeMaxLengthAndSurrogates() {
        val error = "failed at \uD83D\uDE00\uD83D\uDE00 boundary"
        val result = ReplyTextFormatter.summariseError(error, maxChars = 14)

        assertTrue(result.length <= 14)
        assertTrue(result.endsWith("…"))
        assertWellFormedUtf16(result)
    }

    private fun assertWellFormedUtf16(text: String) {
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c.isHighSurrogate()) {
                assertTrue("unpaired high surrogate at $i", i + 1 < text.length && text[i + 1].isLowSurrogate())
                i += 2
            } else {
                assertTrue("unpaired low surrogate at $i", !c.isLowSurrogate())
                i += 1
            }
        }
    }
}
