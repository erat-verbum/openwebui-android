package com.openwebui.android.share

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PromptTemplatesTest {
    @Test
    fun `explain text includes instruction and shared text`() {
        val prompt = PromptTemplates.explain("Open WebUI is a chat interface.")
        assertTrue(prompt.contains("Explain this"))
        assertTrue(prompt.contains("Open WebUI is a chat interface."))
    }

    @Test
    fun `explain text trims input`() {
        val prompt = PromptTemplates.explain("  padded  ")
        assertTrue(prompt.contains("padded"))
        assertFalse(prompt.contains("  padded  "))
    }

    @Test
    fun `explain blank text still has instruction`() {
        val prompt = PromptTemplates.explain("   ")
        assertTrue(prompt.contains("Explain this"))
    }

    @Test
    fun `explain with attachment and no text reads naturally`() {
        val prompt = PromptTemplates.explainWithAttachment(null)
        assertTrue(prompt.contains("Explain this"))
        assertTrue(prompt.contains("attached", ignoreCase = true))
        assertFalse(prompt.contains("null"))
    }

    @Test
    fun `explain with attachment includes shared text when present`() {
        val prompt = PromptTemplates.explainWithAttachment("Focus on section 2")
        assertTrue(prompt.contains("Explain this"))
        assertTrue(prompt.contains("attached", ignoreCase = true))
        assertTrue(prompt.contains("Focus on section 2"))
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
