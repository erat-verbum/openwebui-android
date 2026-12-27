package com.openwebui.android.notify

import com.openwebui.android.auth.TokenProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class SocketIoClientTest {
    @Test
    fun connectsAuthenticatesAnswersPingAndDeliversChatEvent() = runBlocking {
        val server = MockWebServer()
        val clientFrames = LinkedBlockingQueue<String>()
        val serverListener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send("0{\"sid\":\"engine\",\"pingInterval\":25000,\"pingTimeout\":20000}")
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                clientFrames.offer(text)
                if (text.startsWith("40")) {
                    webSocket.send("40{\"sid\":\"socket\"}")
                    webSocket.send("2")
                    webSocket.send(
                        "42[\"events\",{\"chat_id\":\"chat-1\",\"message_id\":\"msg-1\"," +
                            "\"data\":{\"type\":\"chat:completion\",\"data\":{\"done\":true,\"content\":\"Done\"}}}]",
                    )
                }
            }
        }
        server.enqueue(MockResponse().withWebSocketUpgrade(serverListener))
        server.start()

        val events = LinkedBlockingQueue<ChatEvent>()
        val states = CopyOnWriteArrayList<Boolean>()
        val tokenProvider = object : TokenProvider {
            override suspend fun accessToken(forceRefresh: Boolean): String = "secret-token"
            override suspend fun onUnauthorized(failedToken: String?) = Unit
        }
        val httpClient = OkHttpClient()
        val client = SocketIoClient(
            okHttpClient = httpClient,
            urlFactory = { "ws://${server.hostName}:${server.port}/ws/socket.io/?EIO=4&transport=websocket" },
            tokenProvider = tokenProvider,
            onChatEvent = { events.offer(it) },
            onConnectionState = { states.add(it) },
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

        try {
            client.connect(scope)

            val connectFrame = awaitFrame(clientFrames) { it.startsWith("40") }
            assertEquals("40{\"token\":\"secret-token\"}", connectFrame)

            assertEquals("3", awaitFrame(clientFrames) { it == "3" })

            val event = awaitValue(events)
            assertEquals(ChatEvent("chat-1", "chat:completion", true, "Done", null), event)

            awaitUntil { client.isConnected.value }
            assertTrue(states.contains(true))
        } finally {
            client.disconnect()
            scope.cancel()
            server.shutdown()
            httpClient.dispatcher.executorService.shutdown()
            httpClient.connectionPool.evictAll()
        }
    }

    private suspend fun awaitFrame(
        queue: LinkedBlockingQueue<String>,
        predicate: (String) -> Boolean,
    ): String {
        val deadline = System.currentTimeMillis() + 5_000L
        while (System.currentTimeMillis() < deadline) {
            val next = queue.poll()
            if (next != null && predicate(next)) return next
            delay(10)
        }
        throw AssertionError("expected frame not seen")
    }

    private suspend fun <T> awaitValue(queue: LinkedBlockingQueue<T>): T {
        val deadline = System.currentTimeMillis() + 5_000L
        while (System.currentTimeMillis() < deadline) {
            val next = queue.poll()
            if (next != null) return next
            delay(10)
        }
        throw AssertionError("expected value not received")
    }

    private suspend fun awaitUntil(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000L
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            delay(10)
        }
        throw AssertionError("condition not met")
    }
    @Test
    fun refreshesTokenAfterHandshake401BeforeReconnecting() = runBlocking {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(401))
        val frames = LinkedBlockingQueue<String>()
        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send("0{}")
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                frames.offer(text)
                if (text.startsWith("40")) {
                    webSocket.send("40{}")
                }
            }
        }
        server.enqueue(MockResponse().withWebSocketUpgrade(listener))
        server.start()

        val currentToken = AtomicReference("old-token")
        val unauthorized = CopyOnWriteArrayList<String?>()
        val tokenProvider = object : TokenProvider {
            override suspend fun accessToken(forceRefresh: Boolean): String = currentToken.get()
            override suspend fun onUnauthorized(failedToken: String?) {
                unauthorized.add(failedToken)
                currentToken.set("new-token")
            }
        }
        val delays = CopyOnWriteArrayList<Long>()
        val httpClient = OkHttpClient()
        val client = SocketIoClient(
            okHttpClient = httpClient,
            urlFactory = { "ws://${server.hostName}:${server.port}/ws/socket.io/?EIO=4&transport=websocket" },
            tokenProvider = tokenProvider,
            onChatEvent = {},
            delayMillis = { millis -> delays.add(millis) },
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

        try {
            client.connect(scope)

            awaitUntil { client.isConnected.value }
            assertEquals(listOf<String?>("old-token"), unauthorized)
            assertEquals("40{\"token\":\"new-token\"}", awaitFrame(frames) { it.startsWith("40") })
            assertEquals(1_000L, delays.first())
        } finally {
            client.disconnect()
            scope.cancel()
            server.shutdown()
            httpClient.dispatcher.executorService.shutdown()
            httpClient.connectionPool.evictAll()
        }
    }

    @Test
    fun handshake403DoesNotRefreshTokenAndReconnectsWithBackoff() = runBlocking {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(403))
        val frames = LinkedBlockingQueue<String>()
        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send("0{}")
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                frames.offer(text)
                if (text.startsWith("40")) {
                    webSocket.send("40{}")
                }
            }
        }
        server.enqueue(MockResponse().withWebSocketUpgrade(listener))
        server.start()

        val unauthorized = CopyOnWriteArrayList<String?>()
        val delays = CopyOnWriteArrayList<Long>()
        val tokenProvider = object : TokenProvider {
            override suspend fun accessToken(forceRefresh: Boolean): String = "blocked-token"
            override suspend fun onUnauthorized(failedToken: String?) {
                unauthorized.add(failedToken)
            }
        }
        val httpClient = OkHttpClient()
        val client = SocketIoClient(
            okHttpClient = httpClient,
            urlFactory = { "ws://${server.hostName}:${server.port}/ws/socket.io/?EIO=4&transport=websocket" },
            tokenProvider = tokenProvider,
            onChatEvent = {},
            delayMillis = { millis -> delays.add(millis) },
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

        try {
            client.connect(scope)

            awaitUntil { client.isConnected.value }
            assertTrue(unauthorized.isEmpty())
            assertEquals("40{\"token\":\"blocked-token\"}", awaitFrame(frames) { it.startsWith("40") })
            assertEquals(1_000L, delays.first())
        } finally {
            client.disconnect()
            scope.cancel()
            server.shutdown()
            httpClient.dispatcher.executorService.shutdown()
            httpClient.connectionPool.evictAll()
        }
    }

    @Test
    fun socketConnectErrorTriggersReconnect() = runBlocking {
        val server = MockWebServer()
        val connections = AtomicInteger(0)
        val frames = LinkedBlockingQueue<String>()
        val firstListener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                connections.incrementAndGet()
                webSocket.send("0{}")
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (text.startsWith("40")) {
                    webSocket.send("44{\"message\":\"connect error\"}")
                }
            }
        }
        val secondListener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                connections.incrementAndGet()
                webSocket.send("0{}")
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                frames.offer(text)
                if (text.startsWith("40")) {
                    webSocket.send("40{}")
                }
            }
        }
        server.enqueue(MockResponse().withWebSocketUpgrade(firstListener))
        server.enqueue(MockResponse().withWebSocketUpgrade(secondListener))
        server.start()

        val delays = CopyOnWriteArrayList<Long>()
        val tokenProvider = object : TokenProvider {
            override suspend fun accessToken(forceRefresh: Boolean): String = "token"
            override suspend fun onUnauthorized(failedToken: String?) = Unit
        }
        val httpClient = OkHttpClient()
        val client = SocketIoClient(
            okHttpClient = httpClient,
            urlFactory = { "ws://${server.hostName}:${server.port}/ws/socket.io/?EIO=4&transport=websocket" },
            tokenProvider = tokenProvider,
            onChatEvent = {},
            delayMillis = { millis -> delays.add(millis) },
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

        try {
            client.connect(scope)

            awaitUntil { client.isConnected.value }
            assertEquals(2, connections.get())
            assertEquals("40{\"token\":\"token\"}", awaitFrame(frames) { it.startsWith("40") })
            assertEquals(1_000L, delays.first())
        } finally {
            client.disconnect()
            scope.cancel()
            server.shutdown()
            httpClient.dispatcher.executorService.shutdown()
            httpClient.connectionPool.evictAll()
        }
    }

    @Test
    fun reconnectBackoffDoublesAndCaps() = runBlocking {
        val server = MockWebServer()
        repeat(6) { server.enqueue(MockResponse().setResponseCode(500)) }
        server.start()

        val delays = CopyOnWriteArrayList<Long>()
        val tokenProvider = object : TokenProvider {
            override suspend fun accessToken(forceRefresh: Boolean): String = "token"
            override suspend fun onUnauthorized(failedToken: String?) = Unit
        }
        val httpClient = OkHttpClient()
        val client = SocketIoClient(
            okHttpClient = httpClient,
            urlFactory = { "ws://${server.hostName}:${server.port}/ws/socket.io/?EIO=4&transport=websocket" },
            tokenProvider = tokenProvider,
            onChatEvent = {},
            initialBackoffMillis = 100L,
            maxBackoffMillis = 500L,
            delayMillis = { millis ->
                delays.add(millis)
                if (delays.size >= 4) awaitCancellation()
            },
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

        try {
            client.connect(scope)

            awaitUntil { delays.size >= 4 }
            assertEquals(listOf(100L, 200L, 400L, 500L), delays.toList())
        } finally {
            client.disconnect()
            scope.cancel()
            server.shutdown()
            httpClient.dispatcher.executorService.shutdown()
            httpClient.connectionPool.evictAll()
        }
    }
}
