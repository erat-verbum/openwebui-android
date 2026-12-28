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
            "${PromptTemplates.DEFAULT_EXPLAIN_PROMPT}\n\nOpen WebUI is a chat interface.",
            prompt,
        )
    }

    @Test
    fun `explain text trims input`() {
        val prompt = PromptTemplates.explain("  padded  ")
        assertTrue(prompt.contains("padded"))
        assertFalse(prompt.contains("  padded  "))
    }

    @Test
    fun `explain blank text still has instruction`() {
        assertEquals(PromptTemplates.DEFAULT_EXPLAIN_PROMPT, PromptTemplates.explain("   "))
        assertEquals(PromptTemplates.DEFAULT_EXPLAIN_PROMPT, PromptTemplates.explain(null))
    }

    @Test
    fun `explain with attachment uses default prompt and optional caption`() {
        assertEquals(PromptTemplates.DEFAULT_EXPLAIN_PROMPT, PromptTemplates.explainWithAttachment(null))
        assertEquals(PromptTemplates.DEFAULT_EXPLAIN_PROMPT, PromptTemplates.explainWithAttachment("   "))
        assertEquals(
            "${PromptTemplates.DEFAULT_EXPLAIN_PROMPT}\n\nFocus on section 2",
            PromptTemplates.explainWithAttachment("  Focus on section 2  "),
        )
    }

    @Test
    fun `custom explain prompt replaces default and keeps shared text below it`() {
        assertEquals(
            "Explain this for a 10 year old:\n\nShared body",
            PromptTemplates.explain("Shared body", "  Explain this for a 10 year old:  "),
        )
        assertEquals(
            "Explain this for a 10 year old:",
            PromptTemplates.explainWithAttachment(null, "Explain this for a 10 year old:"),
        )
        assertEquals(
            "Explain this for a 10 year old:\n\ncaption",
            PromptTemplates.explainWithAttachment("caption", "Explain this for a 10 year old:"),
        )
    }

    @Test
    fun `blank custom prompt falls back to default`() {
        assertEquals(PromptTemplates.DEFAULT_EXPLAIN_PROMPT, PromptTemplates.resolveExplainPrompt("   "))
        assertEquals(PromptTemplates.DEFAULT_EXPLAIN_PROMPT, PromptTemplates.resolveExplainPrompt(null))
        assertEquals(
            "${PromptTemplates.DEFAULT_EXPLAIN_PROMPT}\n\nbody",
            PromptTemplates.explain("body", "  "),
        )
        assertEquals(PromptTemplates.DEFAULT_SUMMARIZE_PROMPT, PromptTemplates.resolveSummarizePrompt(""))
        assertEquals(
            "${PromptTemplates.DEFAULT_SUMMARIZE_PROMPT}\n\nbody",
            PromptTemplates.summarize("body", ""),
        )
    }

    @Test
    fun `summarize uses its own default and custom prompt`() {
        assertEquals(
            "${PromptTemplates.DEFAULT_SUMMARIZE_PROMPT}\n\nLong text",
            PromptTemplates.summarize(" Long text "),
        )
        assertEquals(PromptTemplates.DEFAULT_SUMMARIZE_PROMPT, PromptTemplates.summarizeWithAttachment(null))
        assertEquals(
            "${PromptTemplates.DEFAULT_SUMMARIZE_PROMPT}\n\ncaption",
            PromptTemplates.summarizeWithAttachment(" caption "),
        )
        assertEquals(
            "Give me 3 bullets:\n\nLong text",
            PromptTemplates.summarize("Long text", "Give me 3 bullets:"),
        )
        assertEquals(
            "Give me 3 bullets:\n\ncaption",
            PromptTemplates.summarizeWithAttachment("caption", "Give me 3 bullets:"),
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
    fun `ask with attachment appends trimmed shared caption`() {
        val prompt = PromptTemplates.askWithAttachment("What is this?", "  shared caption  ")
        assertTrue(prompt.startsWith("What is this?"))
        assertTrue(prompt.contains("shared caption"))
        assertFalse(prompt.contains("  shared caption  "))
    }

    @Test
    fun `ask with attachment without caption is just the question`() {
        assertEquals("What is this?", PromptTemplates.askWithAttachment("What is this?", null))
        assertEquals("What is this?", PromptTemplates.askWithAttachment("What is this?", "   "))
    }
}
