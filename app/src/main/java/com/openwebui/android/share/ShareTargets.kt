package com.openwebui.android.share

/** Direct share entry point chosen from Android's share or Process text menu (R6, R7). */
enum class ShareTarget {
    Explain,
    Summarize,
    Translate,
    Ask,
}

class ExplainShareActivity : ShareActivity() {
    override val shareTarget: ShareTarget = ShareTarget.Explain
}

class SummarizeShareActivity : ShareActivity() {
    override val shareTarget: ShareTarget = ShareTarget.Summarize
}

class TranslateShareActivity : ShareActivity() {
    override val shareTarget: ShareTarget = ShareTarget.Translate
}

class AskShareActivity : ShareActivity() {
    override val shareTarget: ShareTarget = ShareTarget.Ask
}
