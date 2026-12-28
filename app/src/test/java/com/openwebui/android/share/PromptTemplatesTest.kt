package com.openwebui.android.share

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PromptTemplatesTest {
    @Test
    fun `explain text includes default instruction and shared text`() {
        val prompt = PromptTemplates.explain("Open WebUI is a chat interface.")
        assertEquals("Explain this\n\nOpen WebUI is a chat interface.", prompt)
    }

    @Test
    fun `explain text trims input`() {
        val prompt = PromptTemplates.explain("  padded  ")
        assertTrue(prompt.contains("padded"))
        assertFalse(prompt.contains("  padded  "))
    }

    @Test
    fun `explain blank text still has instruction`() {
        assertEquals("Explain this", PromptTemplates.explain("   "))
        assertEquals("Explain this", PromptTemplates.explain(null))
    }

    @Test
    fun `explain with attachment uses default prompt and optional caption`() {
        assertEquals("Explain this", PromptTemplates.explainWithAttachment(null))
        assertEquals("Explain this", PromptTemplates.explainWithAttachment("   "))
        assertEquals(
            "Explain this\n\nFocus on section 2",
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
        assertEquals("Explain this", PromptTemplates.resolveExplainPrompt("   "))
        assertEquals("Explain this", PromptTemplates.resolveExplainPrompt(null))
        assertEquals("Explain this\n\nbody", PromptTemplates.explain("body", "  "))
        assertEquals("Summarize this", PromptTemplates.resolveSummarizePrompt(""))
        assertEquals("Summarize this\n\nbody", PromptTemplates.summarize("body", ""))
    }

    @Test
    fun `summarize uses its own default and custom prompt`() {
        assertEquals("Summarize this\n\nLong text", PromptTemplates.summarize(" Long text "))
        assertEquals("Summarize this", PromptTemplates.summarizeWithAttachment(null))
        assertEquals(
            "Summarize this\n\ncaption",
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
