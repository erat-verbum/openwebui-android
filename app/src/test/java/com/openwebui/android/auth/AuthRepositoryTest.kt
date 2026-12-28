package com.openwebui.android.auth

import com.openwebui.android.core.Clock
import com.openwebui.android.data.AppSettings
import com.openwebui.android.data.AuthTokens
import com.openwebui.android.data.SettingsStore
import com.openwebui.android.data.TokenStore
import com.openwebui.android.net.OpenWebUiHttpApi
import com.openwebui.android.net.ServerUrl
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.TimeUnit

class AuthRepositoryTest {
    private lateinit var server: MockWebServer
    private lateinit var baseUrl: String

    private class FakeTokenStore(var tokens: AuthTokens? = null) : TokenStore {
        override suspend fun load(): AuthTokens? = tokens
        override suspend fun save(tokens: AuthTokens) {
            this.tokens = tokens
        }
        override suspend fun clear() {
            tokens = null
        }
    }

    private class FakeSettingsStore(initial: AppSettings = AppSettings()) : SettingsStore {
        private val state = MutableStateFlow(initial)
        override suspend fun current(): AppSettings = state.value
        override suspend fun setServerUrl(url: String?) {
            state.value = state.value.copy(serverUrl = ServerUrl.normalize(url))
        }
        override suspend fun setNotificationsEnabled(enabled: Boolean) {
            state.value = state.value.copy(notificationsEnabled = enabled)
        }

        override suspend fun setNativeFeaturesAvailable(available: Boolean) {
            state.value = state.value.copy(nativeFeaturesAvailable = available)
        }

        override suspend fun clearExceptServer() {
            state.value = state.value.copy(notificationsEnabled = true)
        }
    }

    private class FixedClock(val now: Long) : Clock {
        override fun nowMillis(): Long = now
    }

    private data class Deps(
        val repo: AuthRepositoryImpl,
        val tokenManager: TokenManager,
        val tokenStore: FakeTokenStore,
        val settingsStore: FakeSettingsStore,
    )

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        baseUrl = server.url("/").toString().trimEnd('/')
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun deps(
        tokenStore: FakeTokenStore = FakeTokenStore(),
        settingsStore: FakeSettingsStore = FakeSettingsStore(AppSettings(serverUrl = baseUrl)),
        browserTimeoutMillis: Long = 2_000L,
        clock: Clock = FixedClock(NOW),
    ): Deps {
        val api = OpenWebUiHttpApi(baseUrlProvider = { baseUrl })
        val tokenManager = TokenManager(tokenStore, clock, api)
        val repo = AuthRepositoryImpl(
            api = api,
            tokenManager = tokenManager,
            settingsStore = settingsStore,
            baseUrlProvider = { baseUrl },
            browserTimeoutMillis = browserTimeoutMillis,
            clock = clock,
        )
        return Deps(repo, tokenManager, tokenStore, settingsStore)
    }

    private fun credentialsBody(
        access: String = "access-1",
        refresh: String = "refresh-1",
    ) = """{"session_id":"session-1","token":"$access","token_type":"Bearer","expires_at":${NOW_SECONDS + 900},"refresh_token":"$refresh","refresh_expires_at":${NOW_SECONDS + 7_776_000}}"""

    private fun jwt(payload: String): String {
        val encoder = Base64.getUrlEncoder().withoutPadding()
        val header = encoder.encodeToString("""{"alg":"HS256","typ":"JWT"}""".toByteArray())
        val body = encoder.encodeToString(payload.toByteArray())
        return "$header.$body.signature"
    }

    private fun bodyObject(request: okhttp3.mockwebserver.RecordedRequest): JsonObject =
        Json.parseToJsonElement(request.body.readUtf8()).jsonObject

    @Test
    fun signInCreatesRenewableSessionAndSavesTokens() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"token":"short-token","token_type":"Bearer","expires_at":${NOW_SECONDS + 900}}"""))
        server.enqueue(MockResponse().setBody(credentialsBody()))
        val deps = deps()

        val outcome = deps.repo.signIn("user@example.com", "secret")

        assertEquals(SignInOutcome.SignedIn, outcome)
        val signInRequest = server.takeRequest()
        assertEquals("/api/v1/auths/signin", signInRequest.path)
        assertEquals("POST", signInRequest.method)
        assertNull(signInRequest.getHeader("Authorization"))
        assertNull(signInRequest.getHeader("Origin"))
        assertNull(signInRequest.getHeader("Referer"))
        assertNull(signInRequest.getHeader("X-WebUI-Client"))
        val signInBody = bodyObject(signInRequest)
        assertEquals("user@example.com", (signInBody["email"] as JsonPrimitive).content)
        assertEquals("secret", (signInBody["password"] as JsonPrimitive).content)

        val sessionRequest = server.takeRequest()
        assertEquals("/api/v1/auths/sessions", sessionRequest.path)
        assertEquals("Bearer short-token", sessionRequest.getHeader("Authorization"))
        assertEquals("Open WebUI Android", (bodyObject(sessionRequest)["name"] as JsonPrimitive).content)
        assertNull(sessionRequest.getHeader("Origin"))

        val saved = deps.tokenStore.tokens
        assertEquals("access-1", saved?.accessToken)
        assertEquals("refresh-1", saved?.refreshToken)
        assertEquals("session-1", saved?.sessionId)
        assertEquals((NOW_SECONDS + 900) * 1000L, saved?.accessExpiresAtMillis)
        assertEquals((NOW_SECONDS + 7_776_000) * 1000L, saved?.refreshExpiresAtMillis)
        assertTrue(deps.repo.isSignedIn.value)
    }

    @Test
    fun signInMfaChallengeThenVerifyCreatesSession() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"next_step":"verify","challenge_token":"challenge-1","expires_in":300}""",
            ),
        )
        val deps = deps()
        val first = deps.repo.signIn("user@example.com", "secret")
        assertEquals(SignInOutcome.MfaRequired("challenge-1", 300, recovery = false), first)
        server.takeRequest()

        server.enqueue(MockResponse().setBody("""{"token":"short-token","token_type":"Bearer","expires_at":${NOW_SECONDS + 900}}"""))
        server.enqueue(MockResponse().setBody(credentialsBody()))
        val verified = deps.repo.verifyMfa("challenge-1", "123456")

        assertEquals(SignInOutcome.SignedIn, verified)
        val verifyRequest = server.takeRequest()
        assertEquals("/api/v1/auths/mfa/verify", verifyRequest.path)
        val verifyBody = bodyObject(verifyRequest)
        assertEquals("challenge-1", (verifyBody["challenge_token"] as JsonPrimitive).content)
        assertEquals("123456", (verifyBody["code"] as JsonPrimitive).content)
        assertEquals(false, (verifyBody["recovery"] as JsonPrimitive).content.toBoolean())
        val sessionRequest = server.takeRequest()
        assertEquals("Bearer short-token", sessionRequest.getHeader("Authorization"))
        assertEquals("access-1", deps.tokenStore.tokens?.accessToken)
    }

    @Test
    fun signInEnrollMfaFailsWithBrowserGuidance() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"next_step":"enroll","challenge_token":"challenge-e","expires_in":300}""",
            ),
        )
        val outcome = deps().repo.signIn("user@example.com", "secret")
        assertTrue(outcome is SignInOutcome.Failed)
        assertEquals(
            "Finish setting up two-factor authentication in your browser, then sign in here.",
            (outcome as SignInOutcome.Failed).message,
        )

        server.enqueue(MockResponse().setBody("""{"next_step":"enroll"}"""))
        val withoutToken = deps().repo.signIn("user@example.com", "secret")
        assertTrue(withoutToken is SignInOutcome.Failed)
        assertEquals(
            "Finish setting up two-factor authentication in your browser, then sign in here.",
            (withoutToken as SignInOutcome.Failed).message,
        )
    }

    @Test
    fun signInRecoverMfaFailsWithBrowserResetGuidance() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"next_step":"recover","challenge_token":"challenge-r","expires_in":120}""",
            ),
        )
        val outcome = deps().repo.signIn("user@example.com", "secret")
        assertTrue(outcome is SignInOutcome.Failed)
        assertEquals(
            "Use browser sign-in to reset two-factor authentication.",
            (outcome as SignInOutcome.Failed).message,
        )
    }

    @Test
    fun signInUnknownMfaStepFailsReadably() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"next_step":"unexpected"}"""))
        val outcome = deps().repo.signIn("user@example.com", "secret")
        assertTrue(outcome is SignInOutcome.Failed)
        assertTrue((outcome as SignInOutcome.Failed).message.isNotBlank())
    }

    @Test
    fun signInPendingApproval() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"next_step":"pending"}"""))
        val outcome = deps().repo.signIn("user@example.com", "secret")
        assertTrue(outcome is SignInOutcome.PendingApproval)
        assertTrue((outcome as SignInOutcome.PendingApproval).message!!.isNotBlank())
    }

    @Test
    fun signInFailureUsesServerDetail() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"detail":"The email or password is incorrect."}"""))
        val outcome = deps().repo.signIn("user@example.com", "wrong")
        assertEquals(SignInOutcome.Failed("The email or password is incorrect."), outcome)
    }

    @Test
    fun signOutRevokesThenClearsTokensAndPreferencesExceptServer() = runBlocking {
        val initialTokens = AuthTokens(
            accessToken = "access-1",
            refreshToken = "refresh-1",
            sessionId = "session-1",
            accessExpiresAtMillis = NOW + 10 * 60_000L,
            refreshExpiresAtMillis = NOW + 7 * 24 * 60 * 60_000L,
        )
        val tokenStore = FakeTokenStore(initialTokens)
        val settings = FakeSettingsStore(
            AppSettings(serverUrl = baseUrl, notificationsEnabled = false),
        )
        server.enqueue(MockResponse().setBody("""{"status":true}"""))
        val deps = deps(tokenStore, settings)

        deps.repo.signOut()

        val request = server.takeRequest()
        assertEquals("DELETE", request.method)
        assertEquals("/api/v1/auths/sessions/session-1", request.path)
        assertEquals("Bearer access-1", request.getHeader("Authorization"))
        assertNull(deps.tokenStore.tokens)
        assertTrue(!deps.repo.isSignedIn.value)
        val after = settings.current()
        assertEquals(baseUrl, after.serverUrl)
        assertEquals(true, after.notificationsEnabled)
    }

    @Test
    fun signOutClearsLocalStateOnNetworkFailure() = runBlocking {
        val initialTokens = AuthTokens(
            accessToken = "access-1",
            refreshToken = "refresh-1",
            sessionId = "session-1",
            accessExpiresAtMillis = NOW + 10 * 60_000L,
            refreshExpiresAtMillis = NOW + 7 * 24 * 60 * 60_000L,
        )
        val deps = deps(FakeTokenStore(initialTokens))
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))

        deps.repo.signOut()

        assertNull(deps.tokenStore.tokens)
        assertTrue(!deps.repo.isSignedIn.value)
    }

    @Test
    fun signOutClearsLocalStateWhenRevokeIsCancelled() = runBlocking {
        val initialTokens = AuthTokens(
            accessToken = "access-1",
            refreshToken = "refresh-1",
            sessionId = "session-1",
            accessExpiresAtMillis = NOW + 10 * 60_000L,
            refreshExpiresAtMillis = NOW + 7 * 24 * 60 * 60_000L,
        )
        val tokenStore = FakeTokenStore(initialTokens)
        val settings = FakeSettingsStore(
            AppSettings(serverUrl = baseUrl, notificationsEnabled = false),
        )
        val deps = deps(tokenStore, settings)
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))

        val job = launch(Dispatchers.Default) { deps.repo.signOut() }
        val request = server.takeRequest(2, TimeUnit.SECONDS)
        assertNotNull(request)
        assertEquals("DELETE", request!!.method)
        job.cancel()
        withTimeout(2_000) { job.join() }

        assertNull(deps.tokenStore.tokens)
        assertFalse(deps.repo.isSignedIn.value)
        assertEquals(baseUrl, settings.current().serverUrl)
        assertTrue(settings.current().notificationsEnabled)
    }

    @Test
    fun signInStoresLocalExpiryFromJwtLifetimeUnderClockSkew() = runBlocking {
        val localClock = FixedClock(NOW + 60 * 60_000L)
        val accessToken = jwt("""{"iat":$NOW_SECONDS,"exp":${NOW_SECONDS + 900}}""")
        server.enqueue(
            MockResponse().setBody(
                """{"token":"short-token","token_type":"Bearer","expires_at":${NOW_SECONDS + 900}}""",
            ),
        )
        server.enqueue(MockResponse().setBody(credentialsBody(access = accessToken)))
        val deps = deps(clock = localClock)

        assertEquals(SignInOutcome.SignedIn, deps.repo.signIn("user@example.com", "secret"))

        assertEquals(localClock.now + 900_000L, deps.tokenStore.tokens?.accessExpiresAtMillis)
        assertTrue(deps.repo.awaitLoaded())
    }

    @Test
    fun sessionCreationErrorsMapReauthenticationToBrowserSignInGuidance() = runBlocking {
        val browserGuidanceCases = listOf(
            403 to """{"detail":"reauthentication_required"}""",
            403 to """{"detail":"Use the browser session endpoints."}""",
            403 to """{"detail":"A human session is required."}""",
            404 to """{"detail":"Not Found"}""",
            405 to """{"detail":"Method Not Allowed"}""",
        )
        for ((status, body) in browserGuidanceCases) {
            server.enqueue(
                MockResponse().setBody(
                    """{"token":"short-token","token_type":"Bearer","expires_at":${NOW_SECONDS + 900}}""",
                ),
            )
            server.enqueue(MockResponse().setResponseCode(status).setBody(body))
            val outcome = deps().repo.signIn("user@example.com", "secret")
            assertTrue("status=$status body=$body outcome=$outcome", outcome is SignInOutcome.Failed)
            val message = (outcome as SignInOutcome.Failed).message
            assertTrue("status=$status message=$message", message.contains("Sign in with browser"))
            assertFalse(message.contains("reauthentication_required"))
        }

        server.enqueue(
            MockResponse().setBody(
                """{"token":"short-token","token_type":"Bearer","expires_at":${NOW_SECONDS + 900}}""",
            ),
        )
        server.enqueue(MockResponse().setResponseCode(403).setBody("""{"detail":"Account suspended"}"""))
        val other = deps().repo.signIn("user@example.com", "secret")
        assertEquals(SignInOutcome.Failed("Account suspended"), other)
    }

    @Test
    fun signOutRetriesRevokeOnceAfter401Refresh() = runBlocking {
        val initialTokens = AuthTokens(
            accessToken = "access-1",
            refreshToken = "refresh-1",
            sessionId = "session-1",
            accessExpiresAtMillis = NOW + 10 * 60_000L,
            refreshExpiresAtMillis = NOW + 7 * 24 * 60 * 60_000L,
        )
        val tokenStore = FakeTokenStore(initialTokens)
        val settings = FakeSettingsStore(AppSettings(serverUrl = baseUrl, notificationsEnabled = false))
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"detail":"Invalid token"}"""))
        server.enqueue(MockResponse().setBody(credentialsBody(access = "access-2", refresh = "refresh-2")))
        server.enqueue(MockResponse().setBody("""{"status":true}"""))
        val deps = deps(tokenStore, settings)

        deps.repo.signOut()

        val firstDelete = server.takeRequest()
        assertEquals("DELETE", firstDelete.method)
        assertEquals("/api/v1/auths/sessions/session-1", firstDelete.path)
        assertEquals("Bearer access-1", firstDelete.getHeader("Authorization"))

        val refresh = server.takeRequest()
        assertEquals("POST", refresh.method)
        assertEquals("/api/v1/auths/sessions/refresh", refresh.path)
        val refreshBody = bodyObject(refresh)
        assertEquals("refresh-1", (refreshBody["refresh_token"] as JsonPrimitive).content)

        val retryDelete = server.takeRequest()
        assertEquals("DELETE", retryDelete.method)
        assertEquals("/api/v1/auths/sessions/session-1", retryDelete.path)
        assertEquals("Bearer access-2", retryDelete.getHeader("Authorization"))

        assertNull(deps.tokenStore.tokens)
        assertTrue(!deps.repo.isSignedIn.value)
        assertEquals(baseUrl, settings.current().serverUrl)
        assertEquals(true, settings.current().notificationsEnabled)
    }


    @Test
    fun browserPkceFlowRequestsExchangesAndSavesTokens() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"session_id":"session-browser"}"""))
        server.enqueue(MockResponse().setBody(credentialsBody(access = "browser-access", refresh = "browser-refresh")))
        val deps = deps()

        val browser = deps.repo.startBrowserSignIn().getOrThrow()
        assertEquals("$baseUrl/auth/sessions/session-browser", browser.authorizationUrl)

        val requestRequest = server.takeRequest()
        assertEquals("/api/v1/auths/sessions/requests", requestRequest.path)
        assertNull(requestRequest.getHeader("Authorization"))
        val requestBody = bodyObject(requestRequest)
        assertEquals("Open WebUI Android", (requestBody["name"] as JsonPrimitive).content)
        val redirectUri = (requestBody["redirect_uri"] as JsonPrimitive).content
        val state = (requestBody["state"] as JsonPrimitive).content
        val challenge = (requestBody["code_challenge"] as JsonPrimitive).content
        assertTrue(redirectUri.startsWith("http://127.0.0.1:"))
        assertTrue(redirectUri.endsWith("/callback"))
        assertTrue(state.length >= 32)
        assertTrue(state.matches(Regex("[A-Za-z0-9_-]+")))
        assertEquals(43, challenge.length)

        val deferred = async(Dispatchers.Default) { browser.awaitCallback() }
        withSocket(redirectUri) { socket ->
            val out = socket.getOutputStream()
            out.write(
                ("GET /callback?code=code-123&state=$state HTTP/1.1\r\n" +
                    "Host: 127.0.0.1\r\nConnection: close\r\n\r\n").toByteArray(),
            )
            out.flush()
            socket.getInputStream().readBytes()
        }

        assertEquals(SignInOutcome.SignedIn, deferred.await())
        val exchangeRequest = server.takeRequest()
        assertEquals("/api/v1/auths/sessions/exchange", exchangeRequest.path)
        val exchangeBody = bodyObject(exchangeRequest)
        assertEquals("session-browser", (exchangeBody["session_id"] as JsonPrimitive).content)
        assertEquals("code-123", (exchangeBody["code"] as JsonPrimitive).content)
        assertEquals(redirectUri, (exchangeBody["redirect_uri"] as JsonPrimitive).content)
        val verifier = (exchangeBody["code_verifier"] as JsonPrimitive).content
        assertTrue(verifier.length in 43..128)
        val computedChallenge = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)))
        assertEquals(challenge, computedChallenge)
        assertEquals("browser-access", deps.tokenStore.tokens?.accessToken)
        assertEquals("browser-refresh", deps.tokenStore.tokens?.refreshToken)
    }

    @Test
    fun browserSignInRejectsStateMismatch() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"session_id":"session-browser"}"""))
        val deps = deps(browserTimeoutMillis = 100L)
        val browser = deps.repo.startBrowserSignIn().getOrThrow()
        val requestBody = bodyObject(server.takeRequest())
        val redirectUri = (requestBody["redirect_uri"] as JsonPrimitive).content

        val deferred = async(Dispatchers.Default) { browser.awaitCallback() }
        withSocket(redirectUri) { socket ->
            val out = socket.getOutputStream()
            out.write(
                (
                    "GET /callback?code=code-123&state=wrong-state HTTP/1.1\r\n" +
                        "Host: 127.0.0.1\r\nConnection: close\r\n\r\n"
                    ).toByteArray(),
            )
            out.flush()
            socket.getInputStream().readBytes()
        }

        val outcome = deferred.await()
        assertTrue(outcome is SignInOutcome.Failed)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun browserSignInIgnoresJunkConnectionsThenAcceptsCallback() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"session_id":"session-browser"}"""))
        server.enqueue(MockResponse().setBody(credentialsBody(access = "browser-access", refresh = "browser-refresh")))
        val deps = deps()
        val browser = deps.repo.startBrowserSignIn().getOrThrow()
        val requestBody = bodyObject(server.takeRequest())
        val redirectUri = (requestBody["redirect_uri"] as JsonPrimitive).content
        val state = (requestBody["state"] as JsonPrimitive).content

        val deferred = async(Dispatchers.Default) { browser.awaitCallback() }
        withSocket(redirectUri) { socket ->
            socket.getOutputStream().write(
                ("GET /favicon.ico HTTP/1.1\r\n" +
                    "Host: 127.0.0.1\r\nConnection: close\r\n\r\n").toByteArray(),
            )
            socket.getOutputStream().flush()
            runCatching { socket.getInputStream().readBytes() }
        }
        withSocket(redirectUri) { }
        withSocket(redirectUri) { socket ->
            socket.getOutputStream().write(
                ("GET /callback?code=code-123&state=$state HTTP/1.1\r\n" +
                    "Host: 127.0.0.1\r\nConnection: close\r\n\r\n").toByteArray(),
            )
            socket.getOutputStream().flush()
            runCatching { socket.getInputStream().readBytes() }
        }

        assertEquals(SignInOutcome.SignedIn, withTimeout(2_000) { deferred.await() })
        val exchangeRequest = server.takeRequest()
        assertEquals("/api/v1/auths/sessions/exchange", exchangeRequest.path)
        assertEquals("browser-access", deps.tokenStore.tokens?.accessToken)
    }

    @Test
    fun browserSignInUsesShortInjectedTimeout() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"session_id":"session-browser"}"""))
        val deps = deps(browserTimeoutMillis = 100L)
        val browser = deps.repo.startBrowserSignIn().getOrThrow()
        server.takeRequest()

        val startedNanos = System.nanoTime()
        val outcome = browser.awaitCallback()
        val elapsedMillis = (System.nanoTime() - startedNanos) / 1_000_000L

        assertTrue(outcome is SignInOutcome.Failed)
        assertTrue((outcome as SignInOutcome.Failed).message.contains("Timed out"))
        assertTrue("timeout took ${elapsedMillis}ms", elapsedMillis < 1_500L)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun browserSignInCancelUnblocksAwaitPromptly() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"session_id":"session-browser"}"""))
        val browser = deps().repo.startBrowserSignIn().getOrThrow()
        server.takeRequest()
        val deferred = async(Dispatchers.Default) { browser.awaitCallback() }
        delay(50)

        browser.cancel()
        browser.cancel()
        val outcome = withTimeout(1_000) { deferred.await() }
        assertTrue(outcome is SignInOutcome.Failed)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun browserSignInCancelReturnsFailure() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"session_id":"session-browser"}"""))
        val browser = deps().repo.startBrowserSignIn().getOrThrow()
        server.takeRequest()
        browser.cancel()
        val outcome = browser.awaitCallback()
        assertTrue(outcome is SignInOutcome.Failed)
    }

    @Test
    fun browserSignInCancelDuringExchangeDoesNotSaveTokens() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"session_id":"session-browser"}"""))
        val exchangeReceived = java.util.concurrent.CountDownLatch(1)
        val releaseExchange = java.util.concurrent.CountDownLatch(1)
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                if (request.path == "/api/v1/auths/sessions/exchange") {
                    exchangeReceived.countDown()
                    releaseExchange.await(2, java.util.concurrent.TimeUnit.SECONDS)
                    return MockResponse().setBody(credentialsBody(access = "cancelled-access"))
                }
                return MockResponse().setBody("""{"session_id":"session-browser"}""")
            }
        }
        val deps = deps()
        val browser = deps.repo.startBrowserSignIn().getOrThrow()
        val requestBody = bodyObject(server.takeRequest())
        val redirectUri = (requestBody["redirect_uri"] as JsonPrimitive).content
        val state = (requestBody["state"] as JsonPrimitive).content
        val deferred = async(Dispatchers.Default) { browser.awaitCallback() }
        withSocket(redirectUri) { socket ->
            socket.getOutputStream().write(
                ("GET /callback?code=code-123&state=$state HTTP/1.1\r\n" +
                    "Host: 127.0.0.1\r\nConnection: close\r\n\r\n").toByteArray(),
            )
            socket.getOutputStream().flush()
            runCatching { socket.getInputStream().readBytes() }
        }
        assertTrue(exchangeReceived.await(2, java.util.concurrent.TimeUnit.SECONDS))
        browser.cancel()
        releaseExchange.countDown()
        val outcome = withTimeout(2_000) { deferred.await() }
        assertTrue(outcome is SignInOutcome.Failed)
        assertNull(deps.tokenStore.tokens)
        assertTrue(!deps.repo.isSignedIn.value)
    }

    @Test
    fun browserSignInRequestFailureIsReturnedAsFailure() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(403).setBody("""{"detail":"Not allowed"}"""))
        val result = deps().repo.startBrowserSignIn()
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()!!.message!!.isNotBlank())
    }

    private fun withSocket(redirectUri: String, block: (Socket) -> Unit) {
        val url = redirectUri.toHttpUrl()
        val socket = Socket()
        socket.soTimeout = 5_000
        socket.connect(InetSocketAddress("127.0.0.1", url.port), 2_000)
        try {
            block(socket)
        } finally {
            runCatching { socket.close() }
        }
    }

    private companion object {
        const val NOW = 1_700_000_000_000L
        const val NOW_SECONDS = NOW / 1000
    }
}
