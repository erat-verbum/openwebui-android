package com.openwebui.android.notify

/**
 * Applies one polled snapshot to [tracker]: updates the pending title, drops missing chats
 * without notifying, and completes/fails the chat using [ReplyPollDecision].
 */
internal suspend fun pollPendingChat(
    chat: PendingChat,
    tracker: PendingChatTracker,
    fetcher: ReplySnapshotFetcher,
    onTitle: (String) -> Unit = {},
    onNotFound: () -> Unit = {},
) {
    when (val result = fetcher.fetch(chat.chatId)) {
        SnapshotFetchResult.Failed -> Unit
        SnapshotFetchResult.NotFound -> {
            tracker.cancel(chat.chatId)
            onNotFound()
        }

        is SnapshotFetchResult.Found -> {
            val snapshot = result.snapshot
            if (snapshot.title.isNotBlank()) {
                if (snapshot.title != chat.title) tracker.updateTitle(chat.chatId, snapshot.title)
                onTitle(snapshot.title)
            }
            when (val decision = ReplyPollDecision.evaluate(snapshot)) {
                PollDecision.KeepWaiting -> Unit
                is PollDecision.Ready -> tracker.complete(chat.chatId, decision.text)
                is PollDecision.Failed -> tracker.fail(chat.chatId, decision.error)
            }
        }
    }
}
