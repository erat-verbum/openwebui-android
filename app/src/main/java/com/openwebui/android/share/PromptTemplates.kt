package com.openwebui.android.share

/** User message wording for shared content (R8, D5). */
object PromptTemplates {
    const val BLANK_QUESTION = "Type a question first."

    fun explain(text: String?): String {
        val shared = text?.trim().orEmpty()
        return if (shared.isEmpty()) "Explain this." else "Explain this:\n\n$shared"
    }

    fun explainWithAttachment(text: String?): String {
        val shared = text?.trim().orEmpty()
        return if (shared.isEmpty()) {
            "Explain this attached file. Say what it is and summarize the key points."
        } else {
            "Explain this attached file:\n\n$shared"
        }
    }

    /** Trims the shared caption, if any, into the user's question for an attached item. */
    fun askWithAttachment(question: String, sharedText: String?): String {
        val shared = sharedText?.trim().orEmpty()
        return if (shared.isEmpty()) question else "$question\n\nShared context:\n\n$shared"
    }

    /** Trimmed question, or null when blank. */
    fun cleanQuestion(question: String?): String? =
        question?.trim()?.takeIf { it.isNotEmpty() }
}
