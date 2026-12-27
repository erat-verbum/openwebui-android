package com.openwebui.android.notify

import com.openwebui.android.auth.TokenProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Minimal Engine.IO v4 / Socket.IO v5 client over OkHttp WebSockets (D8, D9).
 *
 * Connects to `{base}/ws/socket.io/?EIO=4&transport=websocket`, authenticates with the native
 * access token, replies to pings and reconnects with exponential backoff and a fresh token.
 */
class SocketIoClient(
    private val okHttpClient: OkHttpClient,
    private val urlFactory: () -> String,
    private val tokenProvider: TokenProvider,
    private val onChatEvent: (ChatEvent) -> Unit,
    private val onConnectionState: (Boolean) -> Unit = {},
    private val initialBackoffMillis: Long = 1_000L,
    private val maxBackoffMillis: Long = 30_000L,
    private val delayMillis: suspend (Long) -> Unit = { delay(it) },
) {
    private val _isConnected = MutableStateFlow(false)
    val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()

    private val lock = Any()
    private var loopJob: Job? = null
    private var generationCounter = 0L
    private var activeGeneration: Long? = null
    private var currentSocket: WebSocket? = null

    fun connect(scope: CoroutineScope) {
        synchronized(lock) {
            if (loopJob?.isActive == true) return
            loopJob = scope.launch {
                try {
                    runLoop()
                } finally {
                    cleanupAfterLoop()
                }
            }
        }
    }

    fun disconnect() {
        val job: Job?
        val socket: WebSocket?
        val changed: Boolean
        synchronized(lock) {
            job = loopJob
            loopJob = null
            activeGeneration = null
            socket = currentSocket
            currentSocket = null
            changed = updateConnectedLocked(false)
        }
        job?.cancel()
        socket?.close(1000, "disconnect")
        if (changed) notifyConnectionState(false)
    }

    private suspend fun runLoop() {
        val base = initialBackoffMillis.coerceAtLeast(1L)
        val max = maxBackoffMillis.coerceAtLeast(base)
        var nextDelay = base
        while (currentCoroutineContext().isActive) {
            val token = try {
                tokenProvider.accessToken()
            } catch (e: CancellationException) {
                currentCoroutineContext().ensureActive()
                null
            } catch (_: Exception) {
                null
            }
            if (token.isNullOrBlank()) {
                setConnected(false)
                delayMillis(nextDelay)
                nextDelay = (nextDelay * 2).coerceAtMost(max)
                continue
            }

            val opened = try {
                connectOnce(token)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
            setConnected(false)
            if (!currentCoroutineContext().isActive) break
            if (opened) nextDelay = base
            delayMillis(nextDelay)
            nextDelay = (nextDelay * 2).coerceAtMost(max)
        }
    }

    private suspend fun connectOnce(token: String): Boolean {
        val request = Request.Builder().url(urlFactory()).build()
        val closed = CompletableDeferred<Boolean>()
        val unauthorized = AtomicBoolean(false)
        var opened = false
        val generation = synchronized(lock) {
            generationCounter += 1
            generationCounter.also { activeGeneration = it }
        }

        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (!isActiveGeneration(generation)) {
                    webSocket.close(1000, null)
                    return
                }
                webSocket.send(EngineIoCodec.connectPacket(token))
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (!isActiveGeneration(generation)) return
                when {
                    EngineIoCodec.isPing(text) -> {
                        EngineIoCodec.pongFor(text)?.let { webSocket.send(it) }
                    }

                    EngineIoCodec.isSocketConnectError(text) -> {
                        setConnected(false)
                        webSocket.close(1000, "connect error")
                        closed.complete(false)
                    }

                    EngineIoCodec.isSocketDisconnect(text) || EngineIoCodec.isClose(text) -> {
                        webSocket.close(1000, null)
                        closed.complete(opened)
                    }

                    EngineIoCodec.isSocketConnect(text) -> {
                        opened = true
                        setConnected(true)
                    }

                    EngineIoCodec.isSocketEvent(text) -> {
                        SocketIoCodec.parseEvent(text)?.let { event ->
                            runCatching { onChatEvent(event) }
                        }
                    }

                    // Engine.IO open ("0{...}") and other frames need no action.
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
                closed.complete(opened)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (isActiveGeneration(generation)) setConnected(false)
                closed.complete(opened)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (response?.code == 401) {
                    unauthorized.set(true)
                }
                if (isActiveGeneration(generation)) setConnected(false)
                closed.complete(opened)
            }
        }

        val socket = okHttpClient.newWebSocket(request, listener)
        val active = synchronized(lock) {
            if (activeGeneration == generation) {
                currentSocket = socket
                true
            } else {
                false
            }
        }
        if (!active) {
            socket.cancel()
            return false
        }

        return try {
            val result = closed.await()
            if (unauthorized.get()) {
                try {
                    tokenProvider.onUnauthorized(token)
                } catch (e: CancellationException) {
                    currentCoroutineContext().ensureActive()
                } catch (_: Exception) {
                    // Reconnect will still try a fresh token on the next iteration.
                }
            }
            result
        } catch (e: CancellationException) {
            socket.cancel()
            throw e
        } finally {
            synchronized(lock) {
                if (activeGeneration == generation) {
                    activeGeneration = null
                    currentSocket = null
                }
            }
            setConnected(false)
        }
    }

    private fun cleanupAfterLoop() {
        val socket: WebSocket?
        val changed: Boolean
        synchronized(lock) {
            activeGeneration = null
            socket = currentSocket
            currentSocket = null
            changed = updateConnectedLocked(false)
        }
        socket?.close(1000, null)
        if (changed) notifyConnectionState(false)
    }

    private fun isActiveGeneration(generation: Long): Boolean =
        synchronized(lock) { activeGeneration == generation }

    private fun setConnected(connected: Boolean) {
        val changed = synchronized(lock) { updateConnectedLocked(connected) }
        if (changed) notifyConnectionState(connected)
    }

    private fun updateConnectedLocked(connected: Boolean): Boolean {
        if (_isConnected.value == connected) return false
        _isConnected.value = connected
        return true
    }

    private fun notifyConnectionState(connected: Boolean) {
        runCatching { onConnectionState(connected) }
    }

    companion object {
        /**
         * Converts an HTTP(S) server base URL (optionally with a path prefix) into the Engine.IO
         * WebSocket URL used by Open WebUI.
         */
        fun buildWebSocketUrl(baseUrl: String): String {
            val trimmed = baseUrl.trim().trimEnd('/')
            val ws = when {
                trimmed.startsWith("https://", ignoreCase = true) ->
                    "wss://" + trimmed.substring("https://".length)

                trimmed.startsWith("http://", ignoreCase = true) ->
                    "ws://" + trimmed.substring("http://".length)

                else -> trimmed
            }
            return "$ws/ws/socket.io/?EIO=4&transport=websocket"
        }
    }
}
