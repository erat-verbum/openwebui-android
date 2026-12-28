package com.openwebui.android.notify

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.openwebui.android.OpenWebUiApp
import com.openwebui.android.core.AppForeground
import com.openwebui.android.core.SystemClock
import com.openwebui.android.di.AppGraph
import com.openwebui.android.net.ChatSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Foreground service that watches pending replies while the app is in the background (D8, R12-R16).
 * Runs only while [PendingChatTracker.pending] is non-empty and stops itself otherwise (N2).
 * Pending clears (notifications disabled or signed out) invalidate in-flight outcomes and stop
 * promptly; foreground start failures stop safely instead of crashing.
 */
class ReplyWatchService : Service() {
    private class OutcomeJob(val generation: Long, val job: Job)

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val socketConnected = AtomicBoolean(false)
    private val stopping = AtomicBoolean(false)
    private val foregroundStarted = AtomicBoolean(false)
    private val chatCacheLock = Any()
    private val chatCache = HashMap<String, PendingChat>()
    private val outcomeJobsLock = Any()
    private val outcomeJobs = LinkedHashMap<Long, OutcomeJob>()
    private var nextOutcomeJobId = 0L

    @Volatile
    private var observedGeneration = 0L

    @Volatile
    private var socketClient: SocketIoClient? = null

    @Volatile
    private var socketGeneration = 0L

    @Volatile
    private var currentBaseUrl: String? = null

    @Volatile
    private var started = false

    @Volatile
    private var stopJob: Job? = null

    private var httpClient: OkHttpClient? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // A new start while a stop is pending supersedes that stop and restarts watching.
        if (stopping.get()) {
            cancelScheduledStop()
            stopping.set(false)
            started = false
        }
        // Android requires startForeground after startForegroundService; once the service is
        // already foregrounded, a repeat start does not repost the waiting notice.
        if (!foregroundStarted.get() && !startForegroundWithWaiting()) {
            requestStop()
            return START_NOT_STICKY
        }

        val graph = graphOrNull()
        if (graph == null) {
            requestStop()
            return START_NOT_STICKY
        }
        if (!ReplyNotifier.canPostNotifications(this)) {
            // Permission may still be pending (first send on Android 13+ triggers the system
            // prompt in MainActivity). Stop watching without discarding pending chats so a
            // later grant can start the watcher again; MainActivity clears pending on denial.
            requestStop()
            return START_NOT_STICKY
        }
        if (started) return START_NOT_STICKY
        if (graph.pendingChatTracker.pending.value.isEmpty()) {
            requestStop()
            return START_NOT_STICKY
        }

        started = true
        serviceScope.launch {
            val settings = attempt { graph.settingsStore.current() }
            if (stopping.get()) return@launch
            if (settings == null) {
                requestStop()
                return@launch
            }
            if (!settings.notificationsEnabled || !settings.nativeFeaturesAvailable) {
                clearPendingAndCache(graph)
                requestStop()
                return@launch
            }
            if (!ReplyNotifier.canPostNotifications(this@ReplyWatchService)) {
                requestStop()
                return@launch
            }
            if (graph.pendingChatTracker.pending.value.isEmpty()) {
                requestStop()
                return@launch
            }
            startWatching(graph)
        }
        return START_NOT_STICKY
    }

    /**
     * Called by Android 15+ if the dataSync foreground service hits its time limit. Declared
     * without `override` because the project compiles against API 34; on Android 15+ the
     * framework dispatches to this matching public method.
     */
    @Suppress("unused")
    fun onTimeout(startId: Int, fgsType: Int) {
        requestStop()
    }

    override fun onDestroy() {
        stopping.set(true)
        cancelScheduledStop()
        cancelAllOutcomeJobs()
        stopSocket()
        serviceScope.cancel()
        synchronized(chatCacheLock) { chatCache.clear() }
        foregroundStarted.set(false)
        httpClient?.let { client ->
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
        httpClient = null
        super.onDestroy()
    }

    private fun graphOrNull(): AppGraph? {
        val app = application as? OpenWebUiApp ?: return null
        return runCatching { app.graph }.getOrNull()
    }

    private fun clearPendingAndCache(graph: AppGraph) {
        graph.pendingChatTracker.clear()
        synchronized(chatCacheLock) { chatCache.clear() }
    }

    private fun startForegroundWithWaiting(): Boolean {
        val startedForeground = attemptForegroundStart {
            ReplyNotifier.ensureChannels(this)
            val type = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            ServiceCompat.startForeground(
                this,
                ReplyNotifier.WAITING_NOTIFICATION_ID,
                ReplyNotifier.buildWaitingNotification(this),
                type,
            )
        }
        if (!startedForeground) return false
        foregroundStarted.set(true)
        return true
    }

    private fun startWatching(graph: AppGraph) {
        val tracker = graph.pendingChatTracker
        val fetcher = ReplySnapshotFetcher(graph.api, graph.tokenProvider)
        observedGeneration = tracker.generation

        serviceScope.launch {
            tracker.outcomes.collect { outcome ->
                launchOutcome(graph, fetcher, outcome)
            }
        }

        serviceScope.launch {
            tracker.pending.collect { list ->
                val currentGeneration = tracker.generation
                val generationChanged = currentGeneration != observedGeneration
                if (generationChanged) {
                    observedGeneration = currentGeneration
                    synchronized(chatCacheLock) { chatCache.clear() }
                    cancelOutcomeJobs { it.generation != currentGeneration }
                }
                synchronized(chatCacheLock) {
                    for (chat in list) {
                        chatCache[chat.chatId] = chat
                    }
                }
                if (list.isEmpty()) {
                    if (generationChanged) {
                        cancelAllOutcomeJobs()
                        requestStop()
                    } else {
                        scheduleStop(tracker)
                    }
                } else {
                    cancelScheduledStop()
                }
            }
        }

        serviceScope.launch {
            while (isActive) {
                tracker.sweep(SystemClock.nowMillis())
                delay(SWEEP_INTERVAL_MILLIS)
            }
        }

        serviceScope.launch {
            while (isActive) {
                if (!ReplyNotifier.canPostNotifications(this@ReplyWatchService)) {
                    requestStop()
                    break
                }
                val pending = tracker.pending.value
                if (pending.isNotEmpty()) {
                    for (chat in pending) {
                        pollChat(graph, fetcher, chat)
                    }
                }
                // Socket is a low-latency accelerator; keep a slower safety poll running even
                // while it reports connected so a dead link cannot silently miss a completion.
                val interval = if (socketConnected.get()) {
                    SAFETY_POLL_INTERVAL_MILLIS
                } else {
                    POLL_INTERVAL_MILLIS
                }
                delay(interval)
            }
        }

        serviceScope.launch {
            val settings = attempt { graph.settingsStore.current() }
            currentBaseUrl = settings?.serverUrl
            connectSocket(graph)
            while (isActive) {
                delay(TOKEN_REFRESH_INTERVAL_MILLIS)
                val refreshedSettings = attempt { graph.settingsStore.current() }
                attempt { graph.tokenProvider.accessToken(forceRefresh = true) }
                currentBaseUrl = refreshedSettings?.serverUrl
                reconnectSocket(graph)
            }
        }
    }

    private fun launchOutcome(
        graph: AppGraph,
        fetcher: ReplySnapshotFetcher,
        outcome: ReplyOutcome,
    ) {
        val generation = outcome.generation
        val jobId = synchronized(outcomeJobsLock) {
            nextOutcomeJobId++
            nextOutcomeJobId
        }
        val job = serviceScope.launch(start = CoroutineStart.LAZY) {
            handleOutcome(graph, fetcher, outcome, generation)
        }
        synchronized(outcomeJobsLock) {
            outcomeJobs[jobId] = OutcomeJob(generation, job)
        }
        job.invokeOnCompletion {
            synchronized(outcomeJobsLock) { outcomeJobs.remove(jobId) }
        }
        job.start()
    }

    private fun cancelOutcomeJobs(predicate: (OutcomeJob) -> Boolean) {
        val jobs = synchronized(outcomeJobsLock) {
            outcomeJobs.values.filter(predicate).map { it.job }
        }
        jobs.forEach { it.cancel() }
    }

    private fun cancelAllOutcomeJobs() {
        cancelOutcomeJobs { true }
    }

    private fun hasActiveOutcomeJobs(): Boolean = synchronized(outcomeJobsLock) {
        outcomeJobs.isNotEmpty()
    }

    private fun connectSocket(graph: AppGraph) {
        val baseUrl = currentBaseUrl
        val generation = ++socketGeneration
        val client = SocketIoClient(
            okHttpClient = okHttpClient(),
            urlFactory = { SocketIoClient.buildWebSocketUrl(baseUrl ?: "") },
            tokenProvider = graph.tokenProvider,
            onChatEvent = { event -> handleSocketEvent(graph, event) },
            onConnectionState = { connected ->
                if (generation == socketGeneration) {
                    socketConnected.set(connected)
                }
            },
        )
        socketClient = client
        client.connect(serviceScope)
    }

    private fun reconnectSocket(graph: AppGraph) {
        val previous = socketClient
        socketClient = null
        socketGeneration++
        socketConnected.set(false)
        previous?.disconnect()
        connectSocket(graph)
    }

    private fun stopSocket() {
        socketGeneration++
        socketConnected.set(false)
        val client = socketClient
        socketClient = null
        client?.disconnect()
    }

    private fun okHttpClient(): OkHttpClient {
        synchronized(this) {
            httpClient?.let { return it }
            val client = OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.MILLISECONDS)
                .addInterceptor(com.openwebui.android.net.LocalHttpOnlyInterceptor())
                .build()
            httpClient = client
            return client
        }
    }

    private fun handleSocketEvent(graph: AppGraph, event: ChatEvent) {
        val tracker = graph.pendingChatTracker
        val title = event.title?.takeIf { it.isNotBlank() }
        if (title != null) {
            tracker.updateTitle(event.chatId, title)
            cacheTitle(event.chatId, title)
        }
        when (val outcome = chatEventOutcome(event)) {
            is ReplyOutcome.Ready -> tracker.complete(outcome.chatId, outcome.replyText)
            is ReplyOutcome.Failed -> tracker.fail(outcome.chatId, outcome.error)
            null -> Unit
        }
    }

    private fun cacheTitle(chatId: String, title: String) {
        if (title.isBlank()) return
        synchronized(chatCacheLock) {
            val cached = chatCache[chatId] ?: return
            chatCache[chatId] = cached.copy(title = title)
        }
    }

    private suspend fun pollChat(graph: AppGraph, fetcher: ReplySnapshotFetcher, chat: PendingChat) {
        pollPendingChat(
            chat = chat,
            tracker = graph.pendingChatTracker,
            fetcher = fetcher,
            onTitle = { title -> cacheTitle(chat.chatId, title) },
            onNotFound = {
                synchronized(chatCacheLock) { chatCache.remove(chat.chatId) }
            },
        )
    }

    private suspend fun handleOutcome(
        graph: AppGraph,
        fetcher: ReplySnapshotFetcher,
        outcome: ReplyOutcome,
        generation: Long,
    ) {
        val chatId = outcome.chatId
        // Always remove the cached entry so skipped outcomes cannot leak it.
        val cached = synchronized(chatCacheLock) { chatCache.remove(chatId) }

        val settings = attempt { graph.settingsStore.current() } ?: return
        if (
            !isOutcomePostable(
                stopping = stopping.get(),
                appForeground = AppForeground.isForeground.value,
                expectedGeneration = generation,
                currentGeneration = graph.pendingChatTracker.generation,
                notificationsEnabled = settings.notificationsEnabled,
                nativeFeaturesAvailable = settings.nativeFeaturesAvailable,
                notificationsAllowed = ReplyNotifier.canPostNotifications(this),
            )
        ) return

        val cachedTitle = cached?.title.orEmpty()
        val snapshot = if (needsSnapshotForNotification(outcome, cachedTitle)) {
            withTimeoutOrNull(OUTCOME_FETCH_TIMEOUT_MILLIS) { fetcher.fetch(chatId) }
                ?.let { it as? SnapshotFetchResult.Found }
                ?.snapshot
        } else {
            null
        }
        val content = resolveNotificationContent(outcome, cachedTitle, snapshot)

        // Re-check after the snapshot fetch: disabling notifications, signing out, opening the
        // app or stopping the service mid-fetch must suppress posting (R13, R15).
        val latestSettings = attempt { graph.settingsStore.current() } ?: return
        if (
            !isOutcomePostable(
                stopping = stopping.get(),
                appForeground = AppForeground.isForeground.value,
                expectedGeneration = generation,
                currentGeneration = graph.pendingChatTracker.generation,
                notificationsEnabled = latestSettings.notificationsEnabled,
                nativeFeaturesAvailable = latestSettings.nativeFeaturesAvailable,
                notificationsAllowed = ReplyNotifier.canPostNotifications(this),
            )
        ) return

        val chat = PendingChat(
            chatId = chatId,
            title = content.title,
            startedAtMillis = cached?.startedAtMillis ?: 0L,
        )
        runCatching {
            when (outcome) {
                is ReplyOutcome.Ready ->
                    ReplyNotifier.postReplyReady(this, chat, ReplyOutcome.Ready(chatId, content.body))

                is ReplyOutcome.Failed ->
                    ReplyNotifier.postReplyFailed(this, chat, ReplyOutcome.Failed(chatId, content.body))
            }
        }
    }

    private suspend fun <T> attempt(block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        currentCoroutineContext().ensureActive()
        null
    } catch (_: Exception) {
        null
    }

    private fun scheduleStop(tracker: PendingChatTracker) {
        synchronized(this) {
            if (stopping.get()) return
            if (stopJob?.isActive == true) return
            stopJob = serviceScope.launch {
                val startedAt = SystemClock.nowMillis()
                val initialGeneration = tracker.generation
                var pollDelay = STOP_MIN_POLL_MILLIS
                while (isActive) {
                    val currentGeneration = tracker.generation
                    if (currentGeneration != initialGeneration) {
                        // Cleared (notifications disabled or signed out): stop promptly.
                        cancelAllOutcomeJobs()
                        break
                    }
                    cancelOutcomeJobs { it.generation != currentGeneration }
                    val elapsed = SystemClock.nowMillis() - startedAt
                    val active = hasActiveOutcomeJobs()
                    if (elapsed >= STOP_GRACE_MILLIS && !active) break
                    if (elapsed >= STOP_MAX_WAIT_MILLIS) {
                        cancelAllOutcomeJobs()
                        break
                    }
                    delay(pollDelay)
                    pollDelay = (pollDelay * 2).coerceAtMost(STOP_MAX_POLL_MILLIS)
                }
                requestStop()
            }
        }
    }

    private fun cancelScheduledStop() {
        synchronized(this) {
            stopJob?.cancel()
            stopJob = null
        }
    }

    private fun requestStop() {
        if (!stopping.compareAndSet(false, true)) return
        cancelScheduledStop()
        cancelAllOutcomeJobs()
        stopSocket()
        synchronized(chatCacheLock) { chatCache.clear() }
        if (foregroundStarted.getAndSet(false)) {
            runCatching { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
        }
        stopSelf()
    }

    companion object {
        private const val SWEEP_INTERVAL_MILLIS = 15_000L
        private const val POLL_INTERVAL_MILLIS = 5_000L
        private const val SAFETY_POLL_INTERVAL_MILLIS = 15_000L
        private const val TOKEN_REFRESH_INTERVAL_MILLIS = 10 * 60 * 1000L
        private const val STOP_GRACE_MILLIS = 500L
        private const val STOP_MIN_POLL_MILLIS = 50L
        private const val STOP_MAX_POLL_MILLIS = 500L
        private const val STOP_MAX_WAIT_MILLIS = 15_000L
        private const val OUTCOME_FETCH_TIMEOUT_MILLIS = 10_000L

        fun start(context: Context) {
            ContextCompat.startForegroundService(context, Intent(context, ReplyWatchService::class.java))
        }
    }
}

/** True when the outcome and cached title are not enough to compose a useful notification. */
internal fun needsSnapshotForNotification(outcome: ReplyOutcome, cachedTitle: String): Boolean {
    if (cachedTitle.isBlank()) return true
    return when (outcome) {
        is ReplyOutcome.Ready -> outcome.replyText.isBlank()
        is ReplyOutcome.Failed -> outcome.error.isBlank()
    }
}

internal data class ReplyNotificationContent(val title: String, val body: String)

/** Chooses title and body for a reply notification, preferring the freshest snapshot fields. */
internal fun resolveNotificationContent(
    outcome: ReplyOutcome,
    cachedTitle: String,
    snapshot: ChatSnapshot?,
): ReplyNotificationContent {
    val title = snapshot?.title?.takeIf { it.isNotBlank() } ?: cachedTitle
    val snapshotFallback = when (outcome) {
        is ReplyOutcome.Ready -> snapshot?.lastAssistantText
        is ReplyOutcome.Failed -> snapshot?.lastAssistantError
    }?.takeIf { it.isNotBlank() }
    val body = when (outcome) {
        is ReplyOutcome.Ready ->
            outcome.replyText.takeIf { it.isNotBlank() } ?: snapshotFallback.orEmpty()

        is ReplyOutcome.Failed ->
            outcome.error.takeIf { it.isNotBlank() } ?: snapshotFallback.orEmpty()
    }
    return ReplyNotificationContent(title = title, body = body)
}

/**
 * Runs a foreground-service start attempt without letting Android 12+ start restrictions or
 * foreground service type errors crash the service.
 */
internal inline fun attemptForegroundStart(block: () -> Unit): Boolean = try {
    block()
    true
} catch (_: Throwable) {
    false
}

/** Re-checks every condition that must hold before and after a snapshot fetch (R13, R15). */
internal fun isOutcomePostable(
    stopping: Boolean,
    appForeground: Boolean,
    expectedGeneration: Long,
    currentGeneration: Long,
    notificationsEnabled: Boolean,
    nativeFeaturesAvailable: Boolean,
    notificationsAllowed: Boolean,
): Boolean = !stopping &&
    !appForeground &&
    expectedGeneration == currentGeneration &&
    notificationsEnabled &&
    nativeFeaturesAvailable &&
    notificationsAllowed
