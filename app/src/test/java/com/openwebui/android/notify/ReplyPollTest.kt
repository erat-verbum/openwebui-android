package com.openwebui.android.notify

import com.openwebui.android.auth.TokenProvider
import com.openwebui.android.core.Clock
import com.openwebui.android.net.ChatCompletionRequest
import com.openwebui.android.net.ChatNotFoundException
import com.openwebui.android.net.ChatRunStarted
import com.openwebui.android.net.ChatSnapshot
import com.openwebui.android.net.FileProcessStatus
import com.openwebui.android.net.OpenWebUiApi
import com.openwebui.android.net.ServerCheckResult
import com.openwebui.android.net.UploadedFile
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReplyPollTest {
    private class FakeClock(var now: Long = 1_000L) : Clock {
        override fun nowMillis(): Long = now
    }

    private class StubApi(private val response: suspend () -> ChatSnapshot) : OpenWebUiApi {
        override suspend fun getChat(accessToken: String, chatId: String): ChatSnapshot = response()
        override suspend fun checkServer(baseUrl: String): ServerCheckResult = error("unused")
        override suspend fun uploadFile(
            accessToken: String,
            fileName: String,
            mimeType: String,
            bytes: ByteArray,
            process: Boolean,
        ): UploadedFile = error("unused")

        override suspend fun startChatCompletion(
            accessToken: String,
            request: ChatCompletionRequest,
        ): ChatRunStarted = error("unused")

        override suspend fun getFileProcessStatus(
            accessToken: String,
            fileId: String,
        ): FileProcessStatus = error("unused")
    }

    private val tokenProvider = object : TokenProvider {
        override suspend fun accessToken(forceRefresh: Boolean): String? = "token"
        override suspend fun onUnauthorized(failedToken: String?) = Unit
    }

    @Test
    fun errorSnapshotIsFailedWhenNotRunning() {
        val decision = ReplyPollDecision.evaluate(
            ChatSnapshot(
                chatId = "chat-1",
                isRunning = false,
                lastAssistantError = "Model overloaded",
                lastAssistantDone = true,
            ),
        )

        assertEquals(PollDecision.Failed("Model overloaded"), decision)
    }

    @Test
    fun errorTakesPrecedenceOverReplyText() {
        val decision = ReplyPollDecision.evaluate(
            ChatSnapshot(
                chatId = "chat-1",
                isRunning = false,
                lastAssistantText = "Partial answer",
                lastAssistantError = "Stopped with error",
                lastAssistantDone = true,
            ),
        )

        assertEquals(PollDecision.Failed("Stopped with error"), decision)
    }

    @Test
    fun doneFalseKeepsWaitingEvenWithTextOrError() {
        val textDecision = ReplyPollDecision.evaluate(
            ChatSnapshot(
                chatId = "chat-1",
                isRunning = false,
                lastAssistantText = "Still streaming?",
                lastAssistantDone = false,
            ),
        )
        val errorDecision = ReplyPollDecision.evaluate(
            ChatSnapshot(
                chatId = "chat-1",
                isRunning = false,
                lastAssistantText = "Partial",
                lastAssistantError = "Transient error",
                lastAssistantDone = false,
            ),
        )

        assertEquals(PollDecision.KeepWaiting, textDecision)
        assertEquals(PollDecision.KeepWaiting, errorDecision)
    }

    @Test
    fun runningAssistantKeepsWaitingEvenWhenDoneFlagTrue() {
        val decision = ReplyPollDecision.evaluate(
            ChatSnapshot(
                chatId = "chat-1",
                isRunning = true,
                lastAssistantText = "Still coming",
                lastAssistantDone = true,
            ),
        )

        assertEquals(PollDecision.KeepWaiting, decision)
    }

    @Test
    fun completedAssistantIsReadyEvenWhenSnapshotStillHasRunIds() {
        val decision = ReplyPollDecision.evaluate(
            ChatSnapshot(
                chatId = "chat-1",
                isRunning = false,
                lastAssistantText = "Final answer",
                lastAssistantDone = true,
                runIds = listOf("background-title-run"),
            ),
        )

        assertEquals(PollDecision.Ready("Final answer"), decision)
    }

    @Test
    fun legacySnapshotWithoutDoneFlagUsesTextWhenNotRunning() {
        val ready = ReplyPollDecision.evaluate(
            ChatSnapshot(
                chatId = "chat-1",
                isRunning = false,
                lastAssistantText = "Legacy answer",
                lastAssistantDone = null,
            ),
        )
        val waiting = ReplyPollDecision.evaluate(
            ChatSnapshot(
                chatId = "chat-1",
                isRunning = false,
                lastAssistantText = "   ",
                lastAssistantDone = null,
            ),
        )

        assertEquals(PollDecision.Ready("Legacy answer"), ready)
        assertEquals(PollDecision.KeepWaiting, waiting)
    }

    @Test
    fun completionErrorEventProducesFailedOutcomeBeforeReady() {
        val objectFrame =
            """42["events",{"chat_id":"chat-1","data":{"type":"chat:completion","data":{"done":true,"error":{"content":"Quota exceeded"}}}}]"""
        val stringFrame =
            """42["events",{"chat_id":"chat-2","data":{"type":"chat:completion","data":{"done":true,"content":"Should not win","error":"Model failed"}}}]"""

        val objectEvent = SocketIoCodec.parseEvent(objectFrame)!!
        val stringEvent = SocketIoCodec.parseEvent(stringFrame)!!

        assertEquals(ReplyOutcome.Failed("chat-1", "Quota exceeded"), chatEventOutcome(objectEvent))
        assertEquals(ReplyOutcome.Failed("chat-2", "Model failed"), chatEventOutcome(stringEvent))
    }

    @Test
    fun normalCompletionEventProducesReadyOutcome() {
        val frame =
            """42["events",{"chat_id":"chat-1","data":{"type":"chat:completion","data":{"done":true,"content":"Answer","title":"Title"}}}]"""
        val event = SocketIoCodec.parseEvent(frame)!!

        assertEquals("Title", event.title)
        assertEquals(ReplyOutcome.Ready("chat-1", "Answer"), chatEventOutcome(event))
        assertNull(
            chatEventOutcome(
                SocketIoCodec.parseEvent(
                    """42["events",{"chat_id":"chat-1","data":{"type":"chat:completion","data":{"done":false,"content":"Partial"}}}]""",
                )!!,
            ),
        )
    }

    @Test
    fun notificationContentUsesSnapshotTitleAndFallsBackToSnapshotTextOrError() {
        val snapshot = ChatSnapshot(
            chatId = "chat-1",
            title = "Fresh title",
            lastAssistantText = "Snapshot reply",
            lastAssistantError = "Snapshot error",
        )

        assertEquals(
            ReplyNotificationContent("Fresh title", "Snapshot reply"),
            resolveNotificationContent(ReplyOutcome.Ready("chat-1", ""), "Old title", snapshot),
        )
        assertEquals(
            ReplyNotificationContent("Fresh title", "Outcome reply"),
            resolveNotificationContent(ReplyOutcome.Ready("chat-1", "Outcome reply"), "Old title", snapshot),
        )
        assertEquals(
            ReplyNotificationContent("Fresh title", "Snapshot error"),
            resolveNotificationContent(ReplyOutcome.Failed("chat-1", ""), "Old title", snapshot),
        )
        assertEquals(
            ReplyNotificationContent("Old title", "Outcome error"),
            resolveNotificationContent(ReplyOutcome.Failed("chat-1", "Outcome error"), "Old title", null),
        )
    }

    @Test
    fun resolverLeavesEmptyBodyForFormatterFallbackWhenNothingAvailable() {
        val ready = resolveNotificationContent(ReplyOutcome.Ready("chat-1", ""), "", null)
        val failed = resolveNotificationContent(ReplyOutcome.Failed("chat-1", ""), "", null)

        assertEquals("", ready.body)
        assertEquals("", failed.body)
        assertEquals("Your reply is ready.", ReplyTextFormatter.summariseReply(ready.body))
        assertEquals("The reply failed.", ReplyTextFormatter.summariseError(failed.body))
    }

    @Test
    fun pollUpdatesTitleWhileRunningThenCompletes() = runTest {
        val tracker = InMemoryPendingChatTracker(FakeClock())
        tracker.track("chat-1", "New Chat")
        val titles = mutableListOf<String>()
        var snapshot = ChatSnapshot(
            chatId = "chat-1",
            title = "Fresh title",
            isRunning = true,
        )
        val fetcher = ReplySnapshotFetcher(StubApi { snapshot }, tokenProvider)

        pollPendingChat(
            chat = tracker.pending.value.single(),
            tracker = tracker,
            fetcher = fetcher,
            onTitle = { titles += it },
        )
        assertEquals("Fresh title", tracker.pending.value.single().title)
        assertTrue(tracker.pending.value.isNotEmpty())

        snapshot = ChatSnapshot(
            chatId = "chat-1",
            title = "Fresh title",
            isRunning = false,
            lastAssistantText = "Final answer",
            lastAssistantDone = true,
            runIds = listOf("title-run"),
        )
        pollPendingChat(
            chat = tracker.pending.value.single(),
            tracker = tracker,
            fetcher = fetcher,
            onTitle = { titles += it },
        )

        assertTrue(tracker.pending.value.isEmpty())
        assertEquals(listOf("Fresh title", "Fresh title"), titles)
        assertEquals(ReplyOutcome.Ready("chat-1", "Final answer"), tracker.outcomes.first())
    }

    @Test
    fun pollCancelsChatSilentlyWhenSnapshotReportsNotFound() = runTest {
        val tracker = InMemoryPendingChatTracker(FakeClock())
        tracker.track("chat-1", "Gone")
        val fetcher = ReplySnapshotFetcher(
            StubApi { throw ChatNotFoundException("Chat not found") },
            tokenProvider,
        )
        var notFound = false

        pollPendingChat(
            chat = tracker.pending.value.single(),
            tracker = tracker,
            fetcher = fetcher,
            onNotFound = { notFound = true },
        )

        assertTrue(notFound)
        assertTrue(tracker.pending.value.isEmpty())
        assertNull(withTimeoutOrNull(50) { tracker.outcomes.first() })
    }

    @Test
    fun pollGenericFailureLeavesPendingChatForNextTick() = runBlocking {
        val tracker = InMemoryPendingChatTracker(FakeClock())
        tracker.track("chat-1", "Chat")
        val failingFetcher = ReplySnapshotFetcher(
            StubApi { throw RuntimeException("network down") },
            tokenProvider,
        )

        pollPendingChat(
            chat = tracker.pending.value.single(),
            tracker = tracker,
            fetcher = failingFetcher,
        )

        assertEquals(1, tracker.pending.value.size)
        assertFalse(tracker.pending.value.isEmpty())
    }

    @Test
    fun definitivelyDoneWithBlankTextIsReadyWithFallbackEmptyPayload() {
        val nullText = ReplyPollDecision.evaluate(
            ChatSnapshot(
                chatId = "chat-1",
                isRunning = false,
                lastAssistantText = null,
                lastAssistantDone = true,
            ),
        )
        val blankText = ReplyPollDecision.evaluate(
            ChatSnapshot(
                chatId = "chat-1",
                isRunning = false,
                lastAssistantText = "  ",
                lastAssistantDone = true,
            ),
        )
        val withError = ReplyPollDecision.evaluate(
            ChatSnapshot(
                chatId = "chat-1",
                isRunning = false,
                lastAssistantText = null,
                lastAssistantError = "Stopped",
                lastAssistantDone = true,
            ),
        )

        assertEquals(PollDecision.Ready(""), nullText)
        assertEquals(PollDecision.Ready(""), blankText)
        assertEquals(PollDecision.Failed("Stopped"), withError)
    }

    @Test
    fun pollCompletesEmptyDoneReplyAndFormatterUsesFallback() = runTest {
        val tracker = InMemoryPendingChatTracker(FakeClock())
        tracker.track("chat-1", "Chat")
        val fetcher = ReplySnapshotFetcher(
            StubApi {
                ChatSnapshot(
                    chatId = "chat-1",
                    title = "Chat",
                    isRunning = false,
                    lastAssistantText = null,
                    lastAssistantDone = true,
                )
            },
            tokenProvider,
        )

        pollPendingChat(
            chat = tracker.pending.value.single(),
            tracker = tracker,
            fetcher = fetcher,
        )

        assertTrue(tracker.pending.value.isEmpty())
        val outcome = tracker.outcomes.first() as ReplyOutcome.Ready
        assertEquals("chat-1", outcome.chatId)
        assertEquals("", outcome.replyText)
        assertEquals("Your reply is ready.", ReplyTextFormatter.summariseReply(outcome.replyText))
    }
    @Test
    fun snapshotNeededOnlyWhenCachedTitleOrOutcomeBodyIsMissing() {
        assertTrue(needsSnapshotForNotification(ReplyOutcome.Ready("c", "answer"), ""))
        assertTrue(needsSnapshotForNotification(ReplyOutcome.Ready("c", "  "), "Chat"))
        assertTrue(needsSnapshotForNotification(ReplyOutcome.Failed("c", ""), "Chat"))
        assertFalse(needsSnapshotForNotification(ReplyOutcome.Ready("c", "answer"), "Chat"))
        assertFalse(needsSnapshotForNotification(ReplyOutcome.Failed("c", "error"), "Chat"))
    }

}
