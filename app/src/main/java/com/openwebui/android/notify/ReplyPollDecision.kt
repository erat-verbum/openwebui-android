package com.openwebui.android.notify

import com.openwebui.android.net.ChatSnapshot

/** Outcome of evaluating a polled [ChatSnapshot] (D8, R12). */
sealed interface PollDecision {
    data object KeepWaiting : PollDecision
    data class Ready(val text: String) : PollDecision
    data class Failed(val error: String) : PollDecision
}

/**
 * Pure completion rules for polled chat snapshots. A failed or completed assistant message is
 * only final once the latest assistant run is no longer generating and has not reported
 * `done = false` (streaming/background title runs do not end the reply early).
 */
object ReplyPollDecision {
    fun evaluate(snapshot: ChatSnapshot): PollDecision {
        if (!snapshot.isRunning && snapshot.lastAssistantDone != false) {
            val error = snapshot.lastAssistantError?.takeIf { it.isNotBlank() }
            if (error != null) return PollDecision.Failed(error)
            val text = snapshot.lastAssistantText?.takeIf { it.isNotBlank() }
            if (text != null) return PollDecision.Ready(text)
            // A definitive done flag without text is still a completed reply; the notification
            // formatter supplies a fallback body.
            if (snapshot.lastAssistantDone == true) return PollDecision.Ready("")
        }
        return PollDecision.KeepWaiting
    }
}
