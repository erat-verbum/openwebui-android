package com.openwebui.android.live

import com.openwebui.android.auth.AuthRepositoryImpl
import com.openwebui.android.auth.SignInOutcome
import com.openwebui.android.auth.TokenManager
import com.openwebui.android.core.SystemClock
import com.openwebui.android.data.AppSettings
import com.openwebui.android.data.AuthTokens
import com.openwebui.android.data.SettingsStore
import com.openwebui.android.data.TokenStore
import com.openwebui.android.net.BackgroundTasksRequest
import com.openwebui.android.net.ChatCompletionRequest
import com.openwebui.android.net.ChatNotFoundException
import com.openwebui.android.net.ChatSnapshot
import com.openwebui.android.net.FreshChatModelResolver
import com.openwebui.android.net.OpenWebUiHttpApi
import com.openwebui.android.net.ServerCheckResult
import com.openwebui.android.net.UserMessageRequest
import com.openwebui.android.notify.ChatEvent
import com.openwebui.android.notify.InMemoryPendingChatTracker
import com.openwebui.android.notify.ReplyOutcome
import com.openwebui.android.notify.ReplyWatchStarter
import com.openwebui.android.notify.SocketIoClient
import com.openwebui.android.share.AttachmentLoadResult
import com.openwebui.android.share.AttachmentLoader
import com.openwebui.android.share.ExplainMode
import com.openwebui.android.share.ExplainSender
import com.openwebui.android.share.SendResult
import com.openwebui.android.share.SharedContent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Opt-in integration tests against a real Open WebUI v0.14.x server.
 *
 * They are skipped unless `OPENWEBUI_LIVE_URL` is set. When it is set,
 * `OPENWEBUI_LIVE_EMAIL` and `OPENWEBUI_LIVE_PASSWORD` are required too. The server needs a
 * working chat model and file-processing embeddings for the chat/attachment tests.
 *
 * Optional `OPENWEBUI_LIVE_EXPECTED_REPLY` asserts that the assistant reply contains that text;
 * leave it unset for a real model (tests only require a non-empty completed reply), or run
 * `scripts/run-live-e2e.sh` which starts a local Open WebUI v0.14.3 + stub model stack.
 *
 * Run with: `OPENWEBUI_LIVE_URL=http://127.0.0.1:3000 OPENWEBUI_LIVE_EMAIL=... \
 * OPENWEBUI_LIVE_PASSWORD=... scripts/run-live-tests.sh`.
 */
class LiveServerTest {
    private data class LiveConfig(val baseUrl: String, val email: String, val password: String)

    private object LiveEnv {
        fun requireOrSkip(): LiveConfig {
            val url = System.getenv("OPENWEBUI_LIVE_URL")?.trim().orEmpty()
            assumeTrue("OPENWEBUI_LIVE_URL is not set; skipping live Open WebUI tests", url.isNotEmpty())
            val email = System.getenv("OPENWEBUI_LIVE_EMAIL")?.trim().orEmpty()
            val password = System.getenv("OPENWEBUI_LIVE_PASSWORD").orEmpty()
            check(email.isNotEmpty() && password.isNotEmpty()) {
                "OPENWEBUI_LIVE_EMAIL and OPENWEBUI_LIVE_PASSWORD must be set when OPENWEBUI_LIVE_URL is set"
            }
            return LiveConfig(url.trimEnd('/'), email, password)
        }

        fun expectedReply(): String = System.getenv("OPENWEBUI_LIVE_EXPECTED_REPLY")?.trim().orEmpty()
    }

    private class LiveTokenStore : TokenStore {
        @Volatile
        var tokens: AuthTokens? = null

        override suspend fun load(): AuthTokens? = tokens
        override suspend fun save(tokens: AuthTokens) {
            this.tokens = tokens
        }

        override suspend fun clear() {
            tokens = null
        }
    }

    private class LiveSettingsStore(initial: AppSettings) : SettingsStore {
        private var value = initial
        override suspend fun current(): AppSettings = value
        override suspend fun setServerUrl(url: String?) {
            value = value.copy(serverUrl = url)
        }

        override suspend fun setNotificationsEnabled(enabled: Boolean) {
            value = value.copy(notificationsEnabled = enabled)
        }

        override suspend fun setNativeFeaturesAvailable(available: Boolean) {
            value = value.copy(nativeFeaturesAvailable = available)
        }

        override suspend fun clearExceptServer() {
            value = value.copy(notificationsEnabled = true)
        }
    }

    private class LiveSession(val baseUrl: String) : AutoCloseable {
        val settingsStore = LiveSettingsStore(AppSettings(serverUrl = baseUrl))
        val tokenStore = LiveTokenStore()
        val client: OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
        val api = OpenWebUiHttpApi(baseUrlProvider = { baseUrl }, client = client)
        val tokenManager = TokenManager(tokenStore, SystemClock, api)
        val authRepository = AuthRepositoryImpl(
            api = api,
            tokenManager = tokenManager,
            settingsStore = settingsStore,
            baseUrlProvider = { baseUrl },
        )

        fun rawCall(
            method: String,
            path: String,
            jsonBody: String? = null,
            token: String? = null,
        ): Pair<Int, String> {
            val builder = Request.Builder().url(baseUrl + path)
            if (token != null) builder.header("Authorization", "Bearer $token")
            when (method.uppercase()) {
                "GET" -> builder.get()
                "DELETE" -> builder.delete()
                else -> builder.method(
                    method.uppercase(),
                    (jsonBody ?: "{}").toRequestBody("application/json".toMediaType()),
                )
            }
            client.newCall(builder.build()).execute().use { response ->
                return response.code to response.body?.string().orEmpty()
            }
        }

        override fun close() {
            runCatching { runBlocking { authRepository.signOut() } }
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }

    private fun withSignedInSession(block: suspend (LiveSession) -> Unit) {
        val config = LiveEnv.requireOrSkip()
        runBlocking {
            val session = LiveSession(config.baseUrl)
            try {
                val outcome = session.authRepository.signIn(config.email, config.password)
                assertEquals("Live sign-in failed: $outcome", SignInOutcome.SignedIn, outcome)
                assertTrue("Expected stored tokens after live sign-in", session.tokenManager.hasSession())
                block(session)
            } finally {
                session.close()
            }
        }
    }

    private suspend fun resolveModel(session: LiveSession): String {
        val selection = FreshChatModelResolver(session.api, session.tokenManager) { session.baseUrl }.resolve()
        assertNotNull("The live server did not resolve any model for a fresh chat", selection)
        return selection!!.model
    }

    private fun backgroundCompletionRequest(model: String, content: String) = ChatCompletionRequest(
        model = model,
        parentId = null,
        userMessage = UserMessageRequest(
            id = UUID.randomUUID().toString(),
            role = "user",
            content = content,
        ),
        id = UUID.randomUUID().toString(),
        sessionId = UUID.randomUUID().toString(),
        backgroundTasks = BackgroundTasksRequest(),
    )

    private suspend fun awaitCompletedSnapshot(
        session: LiveSession,
        chatId: String,
        timeoutMillis: Long = 30_000,
    ): ChatSnapshot {
        val token = session.tokenManager.accessToken() ?: error("No access token")
        val deadline = System.currentTimeMillis() + timeoutMillis
        var last: ChatSnapshot? = null
        while (System.currentTimeMillis() < deadline) {
            val snapshot = session.api.getChat(token, chatId)
            last = snapshot
            if (!snapshot.isRunning && snapshot.lastAssistantDone != false) {
                snapshot.lastAssistantError?.takeIf { it.isNotBlank() }?.let {
                    throw AssertionError("Live reply failed: $it")
                }
                if (!snapshot.lastAssistantText.isNullOrBlank()) return snapshot
            }
            delay(300)
        }
        throw AssertionError("Timed out waiting for live chat $chatId; last snapshot=$last")
    }

    private fun assertLiveReply(text: String?, label: String = "live reply") {
        val actual = text.orEmpty()
        assertTrue("Expected a non-empty $label, got: '$actual'", actual.isNotBlank())
        val expected = LiveEnv.expectedReply()
        if (expected.isNotEmpty()) {
            assertTrue(
                "Expected $label to contain '$expected', got: '$actual'",
                actual.contains(expected),
            )
        }
    }

    @Test
    fun reportsCompatibleVersion() {
        val config = LiveEnv.requireOrSkip()
        val session = LiveSession(config.baseUrl)
        try {
            val result = runBlocking { session.api.checkServer(config.baseUrl) }
            assertTrue("Expected a compatible 0.14.x server, got $result", result is ServerCheckResult.Compatible)
            val version = (result as ServerCheckResult.Compatible).version
            assertTrue("Expected a 0.14.x version, got $version", version.startsWith("0.14."))
        } finally {
            session.close()
        }
    }

    @Test
    fun nativeSignInCreatesRenewableSessionAndResolvesFreshChatModel() {
        withSignedInSession { session ->
            val initial = session.tokenStore.tokens ?: error("Tokens were not stored")
            assertTrue(initial.accessToken.isNotBlank())
            assertTrue(initial.refreshToken.isNotBlank())
            assertTrue(initial.sessionId.isNotBlank())
            assertTrue("Clock-skewed expiry: ${initial.accessExpiresAtMillis}", initial.accessExpiresAtMillis > System.currentTimeMillis())
            assertNull(initial.pendingRefreshRequestId)

            val firstAccess = session.tokenManager.accessToken() ?: error("No access token")
            val refreshed = session.tokenManager.accessToken(forceRefresh = true)
            assertNotNull("Forced refresh failed against the live server", refreshed)
            assertNotEquals("Live refresh should rotate the access token", firstAccess, refreshed)

            val rotated = session.tokenStore.tokens ?: error("Rotated tokens missing")
            assertNotEquals("Live refresh should rotate the refresh token", initial.refreshToken, rotated.refreshToken)
            assertNull("Pending request id should be cleared after a successful refresh", rotated.pendingRefreshRequestId)

            val models = session.api.getModels(refreshed!!)
            assertTrue("Live server must expose at least one model", models.isNotEmpty())
            val resolved = resolveModel(session)
            assertTrue(
                "Resolved model '$resolved' must be one of ${models.map { it.id }}",
                models.any { it.id == resolved },
            )

            val missingId = UUID.randomUUID().toString()
            val failure = try {
                session.api.getChat(refreshed, missingId)
                null
            } catch (e: Exception) {
                e
            }
            assertTrue(
                "A missing chat on the live server should map to ChatNotFoundException, got $failure",
                failure is ChatNotFoundException,
            )
        }
    }

    @Test
    fun wrongPasswordFailsWithoutCreatingSession() {
        val config = LiveEnv.requireOrSkip()
        val session = LiveSession(config.baseUrl)
        try {
            val outcome = runBlocking {
                session.authRepository.signIn(config.email, "definitely-wrong-${UUID.randomUUID()}")
            }
            assertTrue("Expected Failed for wrong credentials, got $outcome", outcome is SignInOutcome.Failed)
            assertFalse(session.authRepository.isSignedIn.value)
            runBlocking { session.authRepository.awaitLoaded() }
            assertNull(session.tokenStore.tokens)
        } finally {
            session.close()
        }
    }

    @Test
    fun signOutRevokesSessionOnLiveServer() {
        val config = LiveEnv.requireOrSkip()
        runBlocking {
            val session = LiveSession(config.baseUrl)
            val outcome = session.authRepository.signIn(config.email, config.password)
            assertEquals("Live sign-in failed: $outcome", SignInOutcome.SignedIn, outcome)
            val tokens = session.tokenStore.tokens ?: error("Tokens missing after live sign-in")
            try {
                session.authRepository.signOut()

                assertNull(session.tokenStore.tokens)
                assertFalse(session.authRepository.isSignedIn.value)

                val (meStatus, _) = session.rawCall("GET", "/api/v1/auths/", token = tokens.accessToken)
                assertEquals("Revoked access token should be rejected by the live server", 401, meStatus)

                val refreshBody = """{"refresh_token":"${tokens.refreshToken}","request_id":"${UUID.randomUUID()}"}"""
                val (refreshStatus, _) = session.rawCall(
                    "POST",
                    "/api/v1/auths/sessions/refresh",
                    jsonBody = refreshBody,
                )
                assertEquals("Revoked refresh token should be rejected by the live server", 401, refreshStatus)
            } finally {
                session.close()
            }
        }
    }

    @Test
    fun socketReceivesLiveBackgroundCompletionAndSnapshotMatches() {
        withSignedInSession { session ->
            val model = resolveModel(session)
            val events = Channel<ChatEvent>(Channel.UNLIMITED)
            val connected = Channel<Unit>(Channel.CONFLATED)
            val socketClient = SocketIoClient(
                okHttpClient = session.client,
                urlFactory = { SocketIoClient.buildWebSocketUrl(session.baseUrl) },
                tokenProvider = session.tokenManager,
                onChatEvent = { events.trySend(it) },
                onConnectionState = { if (it) connected.trySend(Unit) },
                initialBackoffMillis = 200,
                maxBackoffMillis = 2_000,
            )
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            socketClient.connect(scope)
            try {
                withTimeout(20_000) { connected.receive() }

                val token = session.tokenManager.accessToken() ?: error("No access token")
                val started = session.api.startChatCompletion(
                    token,
                    backgroundCompletionRequest(model, "Say hello from the live test socket"),
                )
                assertTrue("No chat_id returned by the live server", started.chatId.isNotBlank())

                var doneEvent: ChatEvent? = null
                withTimeout(30_000) {
                    while (doneEvent == null) {
                        val event = events.receive()
                        if (event.chatId == started.chatId &&
                            event.type == "chat:completion" &&
                            event.done &&
                            !event.hasUpcomingReply
                        ) {
                            doneEvent = event
                        }
                    }
                }
                assertNull("Completion event carried an error: ${doneEvent?.error}", doneEvent?.error)

                val snapshot = awaitCompletedSnapshot(session, started.chatId)
                assertEquals(started.chatId, snapshot.chatId)
                assertTrue("Chat title should be filled from the live server", snapshot.title.isNotBlank())
                assertLiveReply(snapshot.lastAssistantText)
                assertEquals(true, snapshot.lastAssistantDone)
                assertFalse(snapshot.isRunning)
            } finally {
                socketClient.disconnect()
                scope.cancel()
            }
        }
    }

    @Test
    fun explainSenderUploadsProcessesAndTracksLiveReply() {
        withSignedInSession { session ->
            val token = { runBlocking { session.tokenManager.accessToken() ?: error("No access token") } }
            val bytes = "The live attachment marker word is: platypus.".toByteArray()

            // Direct upload + real processing status (requires embeddings configured on the server).
            val uploaded = session.api.uploadFile(token(), "live-notes.txt", "text/plain", bytes, process = true)
            assertNotNull("Upload response JSON should be preserved for the file item", uploaded.raw)
            var status = uploaded.data?.status.orEmpty()
            val api = session.api
            withTimeout(45_000) {
                while (status.isBlank() || status == "pending" || status == "processing") {
                    delay(300)
                    status = api.getFileProcessStatus(token(), uploaded.id).status
                }
            }
            assertEquals("Live file processing should complete", "completed", status)

            // Same-origin file content works with the native bearer token and is rejected without it
            // (the WebView replays subresource requests with this header; there is no token cookie).
            val (contentStatus, contentBody) = session.rawCall(
                "GET",
                "/api/v1/files/${uploaded.id}/content",
                token = token(),
            )
            assertEquals("Authenticated file content fetch should succeed", 200, contentStatus)
            assertTrue(
                "File content should match the uploaded text, got '$contentBody'",
                contentBody.contains("platypus"),
            )
            val (unauthStatus, _) = session.rawCall("GET", "/api/v1/files/${uploaded.id}/content")
            assertEquals("File content without bearer auth should be rejected", 401, unauthStatus)

            val rawUpload = session.api.uploadFile(token(), "raw-live.txt", "text/plain", bytes, process = false)
            assertTrue("Unprocessed upload should still return an id", rawUpload.id.isNotBlank())

            val tracker = InMemoryPendingChatTracker(SystemClock)
            val outcomes = Channel<ReplyOutcome>(Channel.UNLIMITED)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val collectJob = scope.launch { tracker.outcomes.collect { outcomes.trySend(it) } }
            try {
                val sender = ExplainSender(
                    tokenProvider = session.tokenManager,
                    api = session.api,
                    modelProvider = FreshChatModelResolver(session.api, session.tokenManager) { session.baseUrl },
                    pendingTracker = tracker,
                    replyWatchStarter = ReplyWatchStarter { },
                    attachmentLoader = AttachmentLoader {
                        AttachmentLoadResult.Ok("live-notes.txt", "text/plain", bytes)
                    },
                    pollDelay = { delay(it) },
                    pollTimeoutMillis = 120_000,
                )
                val content = SharedContent.Attachment(
                    uriString = "content://live/notes.txt",
                    mimeType = "text/plain",
                    displayName = "live-notes.txt",
                )
                val result = sender.send(content, ExplainMode.Explain)
                assertTrue("Explain failed on the live server: $result", result is SendResult.Success)
                val chatId = (result as SendResult.Success).chatId
                assertEquals(1, tracker.pending.value.count { it.chatId == chatId })

                val snapshot = awaitCompletedSnapshot(session, chatId)
                assertLiveReply(snapshot.lastAssistantText)
                tracker.complete(chatId, snapshot.lastAssistantText.orEmpty())
                val outcome = withTimeout(5_000) { outcomes.receive() }
                assertTrue("Expected a Ready outcome, got $outcome", outcome is ReplyOutcome.Ready)
                assertLiveReply((outcome as ReplyOutcome.Ready).replyText, "ready outcome reply")
                assertFalse(tracker.pending.value.any { it.chatId == chatId })

                val (chatStatus, chatBody) = session.rawCall(
                    "GET",
                    "/api/v1/chats/$chatId",
                    token = token(),
                )
                assertEquals("GET chat details should succeed", 200, chatStatus)
                assertTrue(
                    "The saved live chat should reference the uploaded attachment",
                    chatBody.contains("live-notes.txt"),
                )
            } finally {
                collectJob.cancel()
                scope.cancel()
            }
        }
    }
}
