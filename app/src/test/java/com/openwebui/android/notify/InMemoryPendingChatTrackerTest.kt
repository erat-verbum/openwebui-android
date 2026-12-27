package com.openwebui.android.notify

import com.openwebui.android.core.Clock
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@OptIn(ExperimentalCoroutinesApi::class)
class InMemoryPendingChatTrackerTest {
    private class FakeClock(var now: Long = 1_000L) : Clock {
        override fun nowMillis(): Long = now
    }

    @Test
    fun trackAddsPendingChatWithStartTime() {
        val clock = FakeClock(5_000L)
        val tracker = InMemoryPendingChatTracker(clock)

        tracker.track("chat-1", "First chat")

        assertEquals(
            listOf(PendingChat("chat-1", "First chat", 5_000L)),
            tracker.pending.value,
        )
    }

    @Test
    fun trackIgnoresBlankChatId() {
        val tracker = InMemoryPendingChatTracker(FakeClock())

        tracker.track("", "No id")
        tracker.track("   ", "Still no id")

        assertTrue(tracker.pending.value.isEmpty())
    }

    @Test
    fun trackDuplicateKeepsOriginalStartTimeAndUpdatesNonBlankTitle() {
        val clock = FakeClock(1_000L)
        val tracker = InMemoryPendingChatTracker(clock)
        tracker.track("chat-1", "Old title")

        clock.now = 2_000L
        tracker.track("chat-1", "New title")
        tracker.track("chat-1", "   ")

        val pending = tracker.pending.value.single()
        assertEquals("New title", pending.title)
        assertEquals(1_000L, pending.startedAtMillis)
    }

    @Test
    fun updateTitleChangesOnlyNonBlankTitlesForPendingChats() {
        val clock = FakeClock(1_000L)
        val tracker = InMemoryPendingChatTracker(clock)
        tracker.track("chat-1", "Old")

        tracker.updateTitle("chat-1", "New")
        tracker.updateTitle("chat-1", " ")
        tracker.updateTitle("missing", "Ignored")

        assertEquals("New", tracker.pending.value.single().title)
        assertEquals(1, tracker.pending.value.size)
    }

    @Test
    fun completeRemovesChatAndEmitsReadyOutcome() = runTest {
        val tracker = InMemoryPendingChatTracker(FakeClock())
        val outcomes = mutableListOf<ReplyOutcome>()
        val job = launch(UnconfinedTestDispatcher(testScheduler)) {
            tracker.outcomes.collect { outcomes.add(it) }
        }
        tracker.track("chat-1", "Title")

        assertTrue(tracker.complete("chat-1", "Here is the answer"))
        assertTrue(tracker.pending.value.isEmpty())
        assertEquals(listOf<ReplyOutcome>(ReplyOutcome.Ready("chat-1", "Here is the answer")), outcomes)
        job.cancel()
    }

    @Test
    fun outcomeEmittedBeforeCollectorStartsIsBuffered() = runTest {
        val tracker = InMemoryPendingChatTracker(FakeClock())
        tracker.track("chat-1")

        tracker.complete("chat-1", "Buffered reply")

        assertEquals(
            ReplyOutcome.Ready("chat-1", "Buffered reply"),
            tracker.outcomes.first(),
        )
        assertTrue(tracker.outcomes.replayCache.isEmpty())
    }

    @Test
    fun failRemovesChatAndEmitsFailedOutcome() = runTest {
        val tracker = InMemoryPendingChatTracker(FakeClock())
        val outcomes = mutableListOf<ReplyOutcome>()
        val job = launch(UnconfinedTestDispatcher(testScheduler)) {
            tracker.outcomes.collect { outcomes.add(it) }
        }
        tracker.track("chat-1")

        assertTrue(tracker.fail("chat-1", "Model error"))
        assertTrue(tracker.pending.value.isEmpty())
        assertEquals(listOf<ReplyOutcome>(ReplyOutcome.Failed("chat-1", "Model error")), outcomes)
        job.cancel()
    }

    @Test
    fun duplicateCompletionOrFailureDoesNothing() = runTest {
        val tracker = InMemoryPendingChatTracker(FakeClock())
        val outcomes = mutableListOf<ReplyOutcome>()
        val job = launch(UnconfinedTestDispatcher(testScheduler)) {
            tracker.outcomes.collect { outcomes.add(it) }
        }
        tracker.track("chat-1")

        assertTrue(tracker.complete("chat-1", "Done"))
        assertFalse(tracker.complete("chat-1", "Again"))
        assertFalse(tracker.fail("chat-1", "Late error"))
        assertFalse(tracker.cancel("chat-1"))
        assertEquals(listOf<ReplyOutcome>(ReplyOutcome.Ready("chat-1", "Done")), outcomes)
        job.cancel()
    }

    @Test
    fun cancelRemovesWithoutOutcome() = runTest {
        val tracker = InMemoryPendingChatTracker(FakeClock())
        val outcomes = mutableListOf<ReplyOutcome>()
        val job = launch(UnconfinedTestDispatcher(testScheduler)) {
            tracker.outcomes.collect { outcomes.add(it) }
        }
        tracker.track("chat-1")

        assertTrue(tracker.cancel("chat-1"))
        assertFalse(tracker.cancel("chat-1"))
        assertTrue(tracker.pending.value.isEmpty())
        assertTrue(outcomes.isEmpty())
        job.cancel()
    }

    @Test
    fun clearRemovesEverythingWithoutOutcome() = runTest {
        val tracker = InMemoryPendingChatTracker(FakeClock())
        val outcomes = mutableListOf<ReplyOutcome>()
        val job = launch(UnconfinedTestDispatcher(testScheduler)) {
            tracker.outcomes.collect { outcomes.add(it) }
        }
        tracker.track("chat-1")
        tracker.track("chat-2")

        tracker.clear()

        assertTrue(tracker.pending.value.isEmpty())
        assertTrue(outcomes.isEmpty())
        job.cancel()
    }

    @Test
    fun sweepExpiresExactlyAtThirtyMinutesBoundary() {
        val clock = FakeClock(1_000L)
        val tracker = InMemoryPendingChatTracker(clock, timeoutMillis = 30 * 60 * 1000L)
        tracker.track("chat-1")

        tracker.sweep(clock.now + 30 * 60 * 1000L - 1)
        assertEquals(1, tracker.pending.value.size)

        tracker.sweep(clock.now + 30 * 60 * 1000L)
        assertTrue(tracker.pending.value.isEmpty())
    }

    @Test
    fun sweepOnlyRemovesExpiredChatsAndEmitsNoOutcome() = runTest {
        val clock = FakeClock(1_000L)
        val tracker = InMemoryPendingChatTracker(clock, timeoutMillis = 10_000L)
        val outcomes = mutableListOf<ReplyOutcome>()
        val job = launch(UnconfinedTestDispatcher(testScheduler)) {
            tracker.outcomes.collect { outcomes.add(it) }
        }
        tracker.track("old")
        clock.now = 6_000L
        tracker.track("new")

        tracker.sweep(11_000L)

        assertEquals(listOf("new"), tracker.pending.value.map { it.chatId })
        assertTrue(outcomes.isEmpty())
        job.cancel()
    }

    @Test
    fun scopeAutomaticallySweepsExpiredEntries() = runTest {
        val clock = FakeClock(1_000L)
        val tracker = InMemoryPendingChatTracker(
            clock = clock,
            timeoutMillis = 10_000L,
            scope = backgroundScope,
            sweepIntervalMillis = 1_000L,
        )
        tracker.track("chat-1")

        clock.now = 11_000L
        advanceTimeBy(1_000L)
        runCurrent()

        assertTrue(tracker.pending.value.isEmpty())
    }

    @Test
    fun clearDropsBufferedOutcomes() = runTest {
        val tracker = InMemoryPendingChatTracker(FakeClock())
        tracker.track("chat-1")
        tracker.complete("chat-1", "Buffered reply")
        assertTrue(tracker.pending.value.isEmpty())

        tracker.clear()

        assertNull(withTimeoutOrNull(100) { tracker.outcomes.first() })
    }

    @Test
    fun clearedTrackerEmitsNothingLater() = runTest {
        val tracker = InMemoryPendingChatTracker(FakeClock())
        tracker.track("chat-1")
        tracker.track("chat-2")

        tracker.clear()

        assertFalse(tracker.complete("chat-1", "Late"))
        assertFalse(tracker.fail("chat-2", "Late error"))
        assertTrue(tracker.pending.value.isEmpty())
        assertNull(withTimeoutOrNull(100) { tracker.outcomes.first() })
    }

    @Test
    fun cancelledCollectorRestoresUnreadOutcomesForNextCollector() = runTest {
        val tracker = InMemoryPendingChatTracker(FakeClock())
        tracker.track("chat-1")
        tracker.track("chat-2")
        tracker.complete("chat-1", "First")
        tracker.complete("chat-2", "Second")

        assertEquals(ReplyOutcome.Ready("chat-1", "First"), tracker.outcomes.first())
        assertEquals(ReplyOutcome.Ready("chat-2", "Second"), tracker.outcomes.first())
        assertNull(withTimeoutOrNull(100) { tracker.outcomes.first() })
    }

    @Test
    fun concurrentCompleteEmitsExactlyOneOutcome() = runTest {
        val tracker = InMemoryPendingChatTracker(FakeClock())
        tracker.track("chat-1")
        val threads = 16
        val ready = CountDownLatch(threads)
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(threads)
        try {
            val futures = (1..threads).map {
                pool.submit<Boolean> {
                    ready.countDown()
                    start.await()
                    tracker.complete("chat-1", "Only once")
                }
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            start.countDown()
            val results = futures.map { it.get(5, TimeUnit.SECONDS) }

            assertEquals(1, results.count { it })
            assertTrue(tracker.pending.value.isEmpty())
            assertEquals(ReplyOutcome.Ready("chat-1", "Only once"), tracker.outcomes.first())
            assertNull(withTimeoutOrNull(100) { tracker.outcomes.first() })
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun concurrentTrackAndCompleteIsThreadSafe() = runTest {
        val tracker = InMemoryPendingChatTracker(FakeClock())
        val threads = 8
        val pool = Executors.newFixedThreadPool(threads)
        try {
            val ready = CountDownLatch(threads)
            val start = CountDownLatch(1)
            val futures = (1..threads).map { index ->
                pool.submit<Boolean> {
                    ready.countDown()
                    start.await()
                    val id = "chat-$index"
                    tracker.track(id, "Title $index")
                    tracker.complete(id, "Reply $index")
                }
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            start.countDown()
            assertTrue(futures.all { it.get(5, TimeUnit.SECONDS) })
            assertTrue(tracker.pending.value.isEmpty())
            val outcomes = (1..threads).map { tracker.outcomes.first() }
            assertEquals(threads, outcomes.map { it.chatId }.toSet().size)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun sweepBoundaryWithDefaultThirtyMinuteTimeout() {
        val clock = FakeClock(10_000L)
        val tracker = InMemoryPendingChatTracker(clock)
        tracker.track("chat-1")

        tracker.sweep(10_000L + InMemoryPendingChatTracker.DEFAULT_TIMEOUT_MILLIS - 1)
        assertEquals(1, tracker.pending.value.size)

        tracker.sweep(10_000L + InMemoryPendingChatTracker.DEFAULT_TIMEOUT_MILLIS)
        assertTrue(tracker.pending.value.isEmpty())
    }

    @Test
    fun clearBumpsGenerationAndOtherOperationsDoNot() {
        val tracker = InMemoryPendingChatTracker(FakeClock())
        assertEquals(0L, tracker.generation)

        tracker.track("chat-1")
        tracker.updateTitle("chat-1", "Renamed")
        assertEquals(0L, tracker.generation)

        tracker.complete("chat-1", "Done")
        tracker.sweep(Long.MAX_VALUE)
        tracker.cancel("missing")
        assertEquals(0L, tracker.generation)

        tracker.clear()
        assertEquals(1L, tracker.generation)

        tracker.clear()
        assertEquals(2L, tracker.generation)
    }

    @Test
    fun clearDiscardsBufferedOutcomeSoNextCollectorOnlySeesNewOutcomes() = runTest {
        val tracker = InMemoryPendingChatTracker(FakeClock())
        tracker.track("chat-1")
        tracker.complete("chat-1", "Stale reply")
        tracker.clear()

        tracker.track("chat-2")
        tracker.complete("chat-2", "Fresh reply")

        assertEquals(ReplyOutcome.Ready("chat-2", "Fresh reply"), tracker.outcomes.first())
        assertNull(withTimeoutOrNull(100) { tracker.outcomes.first() })
    }

    @Test
    fun concurrentClearsBumpGenerationOncePerCall() {
        val tracker = InMemoryPendingChatTracker(FakeClock())
        val threads = 8
        val callsPerThread = 50
        val pool = Executors.newFixedThreadPool(threads)
        try {
            val futures = (1..threads).map {
                pool.submit {
                    repeat(callsPerThread) { tracker.clear() }
                }
            }
            futures.forEach { it.get(5, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }

        assertEquals((threads * callsPerThread).toLong(), tracker.generation)
    }
}
