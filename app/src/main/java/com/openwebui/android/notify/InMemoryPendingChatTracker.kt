package com.openwebui.android.notify

import com.openwebui.android.core.Clock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Thread-safe in-memory [PendingChatTracker] (D8). Nothing is persisted (R16).
 *
 * [outcomes] buffers several events so outcomes emitted before a collector (for example the
 * reply watcher service) starts are not lost. [clear] drops both pending chats and buffered
 * outcomes.
 *
 * An optional [scope] enables a periodic sweep loop for legacy callers; production leaves it
 * null and the watcher service sweeps explicitly.
 */
class InMemoryPendingChatTracker(
    private val clock: Clock,
    private val timeoutMillis: Long = DEFAULT_TIMEOUT_MILLIS,
    scope: CoroutineScope? = null,
    private val sweepIntervalMillis: Long = DEFAULT_SWEEP_INTERVAL_MILLIS,
) : PendingChatTracker {

    private val lock = Any()
    private val entries = LinkedHashMap<String, PendingChat>()
    private var generationCounter = 0L

    override val generation: Long
        get() = synchronized(lock) { generationCounter }

    private val _pending = MutableStateFlow<List<PendingChat>>(emptyList())
    override val pending: StateFlow<List<PendingChat>> = _pending.asStateFlow()

    private val _outcomes = OutcomeBus<ReplyOutcome>(OUTCOME_BUFFER_CAPACITY)
    override val outcomes: SharedFlow<ReplyOutcome> = _outcomes

    init {
        if (scope != null) {
            scope.launch {
                while (isActive) {
                    delay(sweepIntervalMillis)
                    sweep(clock.nowMillis())
                }
            }
        }
    }

    override fun track(chatId: String, title: String) {
        if (chatId.isBlank()) return
        synchronized(lock) {
            val existing = entries[chatId]
            val updated = if (existing == null) {
                PendingChat(chatId = chatId, title = title, startedAtMillis = clock.nowMillis())
            } else {
                existing.copy(title = if (title.isNotBlank()) title else existing.title)
            }
            entries[chatId] = updated
            publishLocked()
        }
    }

    override fun updateTitle(chatId: String, title: String) {
        if (chatId.isBlank() || title.isBlank()) return
        synchronized(lock) {
            val existing = entries[chatId] ?: return
            if (existing.title == title) return
            entries[chatId] = existing.copy(title = title)
            publishLocked()
        }
    }

    override fun complete(chatId: String, replyText: String): Boolean = synchronized(lock) {
        val removed = entries.remove(chatId) ?: return false
        publishLocked()
        _outcomes.tryEmit(ReplyOutcome.Ready(removed.chatId, replyText))
        true
    }

    override fun fail(chatId: String, error: String): Boolean = synchronized(lock) {
        val removed = entries.remove(chatId) ?: return false
        publishLocked()
        _outcomes.tryEmit(ReplyOutcome.Failed(removed.chatId, error))
        true
    }

    override fun cancel(chatId: String): Boolean = synchronized(lock) {
        removeLocked(chatId) != null
    }

    override fun clear() {
        synchronized(lock) {
            generationCounter++
            entries.clear()
            publishLocked()
            _outcomes.clear()
        }
    }

    override fun sweep(nowMillis: Long) {
        synchronized(lock) {
            val iterator = entries.values.iterator()
            var changed = false
            while (iterator.hasNext()) {
                val chat = iterator.next()
                if (nowMillis - chat.startedAtMillis >= timeoutMillis) {
                    iterator.remove()
                    changed = true
                }
            }
            if (changed) publishLocked()
        }
    }

    private fun removeLocked(chatId: String): PendingChat? {
        val removed = entries.remove(chatId) ?: return null
        publishLocked()
        return removed
    }

    private fun publishLocked() {
        _pending.value = entries.values.toList()
    }

    companion object {
        const val DEFAULT_TIMEOUT_MILLIS: Long = 30 * 60 * 1000L
        const val DEFAULT_SWEEP_INTERVAL_MILLIS: Long = 15 * 1000L
        const val OUTCOME_BUFFER_CAPACITY: Int = 64
    }
}

/**
 * Zero-replay broadcast flow that buffers outcomes emitted before any collector attaches and
 * discards them on [clear]. Unread values from a cancelled collector are restored for the next
 * collector so a service restart does not lose outcomes.
 */
private class OutcomeBus<T>(private val capacity: Int) : SharedFlow<T> {
    private class Subscriber<T> {
        val values = ArrayDeque<T>()
        val signal = Channel<Unit>(Channel.CONFLATED)
    }

    private val lock = Any()
    private val queued = ArrayDeque<T>()
    private val subscribers = mutableListOf<Subscriber<T>>()

    override val replayCache: List<T> = emptyList()

    fun tryEmit(value: T): Boolean {
        synchronized(lock) {
            if (subscribers.isEmpty()) {
                while (queued.size >= capacity) queued.removeFirst()
                queued.addLast(value)
            } else {
                for (subscriber in subscribers) {
                    subscriber.values.addLast(value)
                    subscriber.signal.trySend(Unit)
                }
            }
        }
        return true
    }

    fun clear() {
        synchronized(lock) {
            queued.clear()
            for (subscriber in subscribers) {
                subscriber.values.clear()
            }
        }
    }

    override suspend fun collect(collector: FlowCollector<T>): Nothing {
        val subscriber = Subscriber<T>()
        synchronized(lock) {
            if (subscribers.isEmpty()) {
                while (queued.isNotEmpty()) {
                    subscriber.values.addLast(queued.removeFirst())
                }
            }
            subscribers.add(subscriber)
        }
        try {
            while (true) {
                val value = synchronized(lock) { subscriber.values.removeFirstOrNull() }
                if (value != null) {
                    collector.emit(value)
                } else {
                    subscriber.signal.receive()
                }
            }
        } finally {
            synchronized(lock) {
                subscribers.remove(subscriber)
                if (subscribers.isEmpty()) {
                    while (subscriber.values.isNotEmpty()) {
                        queued.addFirst(subscriber.values.removeLast())
                        while (queued.size > capacity) queued.removeLast()
                    }
                } else {
                    subscriber.values.clear()
                }
            }
            subscriber.signal.close()
        }
    }
}
