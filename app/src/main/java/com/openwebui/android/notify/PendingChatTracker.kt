package com.openwebui.android.notify

import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

data class PendingChat(
    val chatId: String,
    val title: String = "",
    val startedAtMillis: Long,
)

sealed interface ReplyOutcome {
    val chatId: String
    /** Tracker generation at emission time, so outcomes cleared in a race are discarded. */
    val generation: Long

    data class Ready(
        override val chatId: String,
        val replyText: String,
        override val generation: Long = 0L,
    ) : ReplyOutcome

    data class Failed(
        override val chatId: String,
        val error: String,
        override val generation: Long = 0L,
    ) : ReplyOutcome
}

/**
 * In-memory set of chats with a reply generating (D8). Nothing is persisted (R16).
 * Implementations time out pending chats after 30 minutes.
 */
interface PendingChatTracker {
    val pending: StateFlow<List<PendingChat>>
    val outcomes: SharedFlow<ReplyOutcome>

    /** Incremented by [clear] so in-flight work can discard stale outcomes. */
    val generation: Long get() = 0L

    fun track(chatId: String, title: String = "")

    fun updateTitle(chatId: String, title: String)

    /** Removes [chatId] and emits [ReplyOutcome.Ready] when it was pending. */
    fun complete(chatId: String, replyText: String): Boolean

    /** Removes [chatId] and emits [ReplyOutcome.Failed] when it was pending. */
    fun fail(chatId: String, error: String): Boolean

    /** Removes [chatId] without notifying. */
    fun cancel(chatId: String): Boolean

    /** Drops expired entries; called by the watcher service. */
    fun sweep(nowMillis: Long)

    fun clear()
}

/** Starts the foreground reply watcher (implemented by ReplyWatchService). */
fun interface ReplyWatchStarter {
    fun start()
}
