package com.openwebui.android.share

/** Custom share-menu prompts stored in settings; null/blank means use the default. */
data class SharePrompts(
    val explain: String? = null,
    val summarize: String? = null,
)

/** User message wording for shared content (R8, R18, D5). */
object PromptTemplates {
    const val BLANK_QUESTION = "Type a question first."
    const val DEFAULT_EXPLAIN_PROMPT =
        "Explain this. Be factual, concise, and easily understandable. " +
            "Use bullet points and Markdown formatting. " +
            "If a single term is sent that is not a proper noun, give its definition and etymology."
    const val DEFAULT_SUMMARIZE_PROMPT =
        "Summarize this. Be factual, concise, and easily understandable. " +
            "Use bullet points and Markdown formatting."

    fun resolveExplainPrompt(custom: String?): String =
        cleanPrompt(custom) ?: DEFAULT_EXPLAIN_PROMPT

    fun resolveSummarizePrompt(custom: String?): String =
        cleanPrompt(custom) ?: DEFAULT_SUMMARIZE_PROMPT

    private fun cleanPrompt(prompt: String?): String? =
        prompt?.trim()?.takeIf { it.isNotEmpty() }

    private fun promptWithContent(prompt: String, text: String?): String {
        val shared = text?.trim().orEmpty()
        return if (shared.isEmpty()) prompt else "$prompt\n\n$shared"
    }

    fun explain(text: String?, prompt: String? = null): String =
        promptWithContent(resolveExplainPrompt(prompt), text)

    fun explainWithAttachment(text: String?, prompt: String? = null): String =
        promptWithContent(resolveExplainPrompt(prompt), text)

    fun summarize(text: String?, prompt: String? = null): String =
        promptWithContent(resolveSummarizePrompt(prompt), text)

    fun summarizeWithAttachment(text: String?, prompt: String? = null): String =
        promptWithContent(resolveSummarizePrompt(prompt), text)

    /** Trims the shared caption, if any, into the user's question for an attached item. */
    fun askWithAttachment(question: String, sharedText: String?): String {
        val shared = sharedText?.trim().orEmpty()
        return if (shared.isEmpty()) question else "$question\n\nShared context:\n\n$shared"
    }

    /** Trimmed question, or null when blank. */
    fun cleanQuestion(question: String?): String? =
        question?.trim()?.takeIf { it.isNotEmpty() }

    /**
     * Composer prefill for Ask with shared text: a Markdown blockquote (`> `) of every
     * shared line followed by a blank line (two newlines) so the cursor starts on the next
     * line outside the quote for the user's question (D7).
     */
    fun askPrefill(text: String): String {
        val normalized = text.trim()
            .replace("\r\n", "\n")
            .replace('\r', '\n')
        if (normalized.isEmpty()) return ""
        val quoted = normalized.lines().joinToString("\n") { line ->
            if (line.isEmpty()) ">" else "> $line"
        }
        return "$quoted\n\n"
    }
}
