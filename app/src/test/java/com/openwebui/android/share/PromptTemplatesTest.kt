package com.openwebui.android.share

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PromptTemplatesTest {
    @Test
    fun `default prompts require factual concise understandable bulleted markdown`() {
        for (prompt in listOf(
            PromptTemplates.DEFAULT_EXPLAIN_PROMPT,
            PromptTemplates.DEFAULT_SUMMARIZE_PROMPT,
        )) {
            assertTrue(prompt, prompt.contains("factual"))
            assertTrue(prompt, prompt.contains("concise"))
            assertTrue(prompt, prompt.contains("easily understandable"))
            assertTrue(prompt, prompt.contains("bullet points"))
            assertTrue(prompt, prompt.contains("Markdown"))
        }
        assertTrue(PromptTemplates.DEFAULT_EXPLAIN_PROMPT.startsWith("Explain this"))
        assertTrue(PromptTemplates.DEFAULT_SUMMARIZE_PROMPT.startsWith("Summarize this"))
    }

    @Test
    fun `default explain prompt requests definition and etymology for single non-proper-noun terms`() {
        val explain = PromptTemplates.DEFAULT_EXPLAIN_PROMPT
        assertTrue(explain.contains("single term"))
        assertTrue(explain.contains("not a proper noun"))
        assertTrue(explain.contains("definition"))
        assertTrue(explain.contains("etymology"))
        assertFalse(PromptTemplates.DEFAULT_SUMMARIZE_PROMPT.contains("etymology"))
    }

    @Test
    fun `explain text includes default instruction and shared text`() {
        val prompt = PromptTemplates.explain("Open WebUI is a chat interface.")
        assertEquals(
            "> Open WebUI is a chat interface.\n\n${PromptTemplates.DEFAULT_EXPLAIN_PROMPT}",
            prompt,
        )
    }

    @Test
    fun `explain text trims input`() {
        val prompt = PromptTemplates.explain("  padded  ")
        assertTrue(prompt.startsWith("> padded\n\n"))
        assertFalse(prompt.contains("  padded  "))
    }

    @Test
    fun `explain text quotes every shared line above the instruction`() {
        assertEquals(
            "> First line\n>\n> Second line\n\n${PromptTemplates.DEFAULT_EXPLAIN_PROMPT}",
            PromptTemplates.explain("First line\r\n\r\nSecond line"),
        )
    }

    @Test
    fun `explain blank text still has instruction`() {
        assertEquals(PromptTemplates.DEFAULT_EXPLAIN_PROMPT, PromptTemplates.explain("   "))
        assertEquals(PromptTemplates.DEFAULT_EXPLAIN_PROMPT, PromptTemplates.explain(null))
    }

    @Test
    fun `explain with attachment uses default prompt and optional caption`() {
        assertEquals(PromptTemplates.DEFAULT_EXPLAIN_PROMPT, PromptTemplates.explain(null))
        assertEquals(PromptTemplates.DEFAULT_EXPLAIN_PROMPT, PromptTemplates.explain("   "))
        assertEquals(
            "> Focus on section 2\n\n${PromptTemplates.DEFAULT_EXPLAIN_PROMPT}",
            PromptTemplates.explain("  Focus on section 2  "),
        )
    }

    @Test
    fun `custom explain prompt replaces default and quotes shared text above it`() {
        assertEquals(
            "> Shared body\n\nExplain this for a 10 year old:",
            PromptTemplates.explain("Shared body", "  Explain this for a 10 year old:  "),
        )
        assertEquals(
            "Explain this for a 10 year old:",
            PromptTemplates.explain(null, "Explain this for a 10 year old:"),
        )
        assertEquals(
            "> caption\n\nExplain this for a 10 year old:",
            PromptTemplates.explain("caption", "Explain this for a 10 year old:"),
        )
    }

    @Test
    fun `blank custom prompt falls back to default`() {
        assertEquals(PromptTemplates.DEFAULT_EXPLAIN_PROMPT, PromptTemplates.resolveExplainPrompt("   "))
        assertEquals(PromptTemplates.DEFAULT_EXPLAIN_PROMPT, PromptTemplates.resolveExplainPrompt(null))
        assertEquals(
            "> body\n\n${PromptTemplates.DEFAULT_EXPLAIN_PROMPT}",
            PromptTemplates.explain("body", "  "),
        )
        assertEquals(PromptTemplates.DEFAULT_SUMMARIZE_PROMPT, PromptTemplates.resolveSummarizePrompt(""))
        assertEquals(
            "> body\n\n${PromptTemplates.DEFAULT_SUMMARIZE_PROMPT}",
            PromptTemplates.summarize("body", ""),
        )
    }

    @Test
    fun `summarize uses its own default and custom prompt`() {
        assertEquals(
            "> Long text\n\n${PromptTemplates.DEFAULT_SUMMARIZE_PROMPT}",
            PromptTemplates.summarize(" Long text "),
        )
        assertEquals(PromptTemplates.DEFAULT_SUMMARIZE_PROMPT, PromptTemplates.summarize(null))
        assertEquals(
            "> caption\n\n${PromptTemplates.DEFAULT_SUMMARIZE_PROMPT}",
            PromptTemplates.summarize(" caption "),
        )
        assertEquals(
            "> Long text\n\nGive me 3 bullets:",
            PromptTemplates.summarize("Long text", "Give me 3 bullets:"),
        )
        assertEquals(
            "> caption\n\nGive me 3 bullets:",
            PromptTemplates.summarize("caption", "Give me 3 bullets:"),
        )
    }

    @Test
    fun `translate defaults to english and quotes shared text`() {
        val instruction =
            "Translate this into English. Be accurate and natural, and preserve the original meaning and formatting."
        assertEquals(instruction, PromptTemplates.translateInstruction(null))
        assertEquals(
            "> Bonjour le monde\n\n$instruction",
            PromptTemplates.translate("Bonjour le monde"),
        )
        assertEquals(instruction, PromptTemplates.translate("   "))
        assertEquals(
            "> caption\n\n$instruction",
            PromptTemplates.translate("  caption  "),
        )
    }

    @Test
    fun `translate uses configured language and blank falls back to default`() {
        assertEquals("German", PromptTemplates.resolveTranslateLanguage("  German  "))
        assertEquals("English", PromptTemplates.resolveTranslateLanguage(""))
        assertEquals("English", PromptTemplates.resolveTranslateLanguage(null))
        assertEquals(
            "> Good morning\n\n" +
                "Translate this into Brazilian Portuguese. Be accurate and natural, " +
                "and preserve the original meaning and formatting.",
            PromptTemplates.translate("Good morning", "  Brazilian Portuguese  "),
        )
        assertEquals(
            "Translate this into English. Be accurate and natural, " +
                "and preserve the original meaning and formatting.",
            PromptTemplates.translate(null, "   "),
        )
    }

    @Test
    fun `ask prefill quotes shared text and leaves cursor on a new line`() {
        assertEquals("> hello\n\n", PromptTemplates.askPrefill("hello"))
        assertEquals("> https://example.com/\n\n", PromptTemplates.askPrefill("  https://example.com/  "))
        assertEquals(
            "> First line\n> Second line\n\n",
            PromptTemplates.askPrefill("First line\r\nSecond line"),
        )
        assertEquals("> one\n>\n> two\n\n", PromptTemplates.askPrefill("one\n\ntwo"))
        assertEquals("", PromptTemplates.askPrefill("   "))
    }

    @Test
    fun `cleanQuestion trims and rejects blank`() {
        assertEquals("What is this?", PromptTemplates.cleanQuestion("  What is this?  "))
        assertNull(PromptTemplates.cleanQuestion("   "))
        assertNull(PromptTemplates.cleanQuestion(null))
    }

    @Test
    fun `ask with attachment quotes trimmed shared caption above the question`() {
        assertEquals(
            "> shared caption\n\nWhat is this?",
            PromptTemplates.askWithAttachment("What is this?", "  shared caption  "),
        )
    }

    @Test
    fun `ask with attachment without caption is just the question`() {
        assertEquals("What is this?", PromptTemplates.askWithAttachment("What is this?", null))
        assertEquals("What is this?", PromptTemplates.askWithAttachment("What is this?", "   "))
    }
}
