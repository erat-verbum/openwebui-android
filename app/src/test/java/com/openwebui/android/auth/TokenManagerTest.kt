package com.openwebui.android.auth

import com.openwebui.android.core.Clock
import com.openwebui.android.data.AuthTokens
import com.openwebui.android.data.TokenStore
import com.openwebui.android.net.ApiException
import com.openwebui.android.net.OpenWebUiHttpApi
import com.openwebui.android.net.SessionCredentials
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList

class TokenManagerTest {
    private lateinit var server: MockWebServer
    private lateinit var baseUrl: String

    private class FakeTokenStore(var tokens: AuthTokens? = null) : TokenStore {
        var loadCalls = 0
        override suspend fun load(): AuthTokens? {
            loadCalls++
            return tokens
        }
        override suspend fun save(tokens: AuthTokens) {
            this.tokens = tokens
        }
        override suspend fun clear() {
            tokens = null
        }
    }

    private class FakeClock(var now: Long) : Clock {
        override fun nowMillis(): Long = now
    }

    private data class RefreshCall(val refreshToken: String, val requestId: String)

    private class FakeRefreshApi(
        var onRefresh: suspend (String, String) -> SessionCredentials = { _, _ ->
            throw IllegalStateException("refresh not configured")
        },
    ) : OpenWebUiHttpApi() {
        val calls = CopyOnWriteArrayList<RefreshCall>()

        override suspend fun refresh(
            refreshToken: String,
            requestId: String,
            baseUrl: String?,
        ): SessionCredentials {
            calls.add(RefreshCall(refreshToken, requestId))
            return onRefresh(refreshToken, requestId)
        }
    }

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

    private fun tokens(
        access: String = "access-old",
        refresh: String = "refresh-old",
        sessionId: String = "session-1",
        expiresInMillis: Long = 10 * 60_000L,
        clock: FakeClock = FakeClock(NOW),
        pendingRefreshRequestId: String? = null,
    ) = AuthTokens(
        accessToken = access,
        refreshToken = refresh,
        sessionId = sessionId,
        accessExpiresAtMillis = clock.now + expiresInMillis,
        refreshExpiresAtMillis = clock.now + 7 * 24 * 60 * 60_000L,
        pendingRefreshRequestId = pendingRefreshRequestId,
    )

    private fun credentials(
        access: String = "access-new",
        refresh: String = "refresh-new",
        sessionId: String = "session-1",
        expiresAtSeconds: Long = NOW_SECONDS + 900,
        refreshExpiresAtSeconds: Long = NOW_SECONDS + 7_776_000,
    ) = SessionCredentials(
        sessionId = sessionId,
        token = access,
        expiresAtSeconds = expiresAtSeconds,
        refreshToken = refresh,
        refreshExpiresAtSeconds = refreshExpiresAtSeconds,
    )

    private fun manager(store: TokenStore, clock: FakeClock, api: OpenWebUiHttpApi): TokenManager =
        TokenManager(store, clock, api)

    private fun credentialBody(
        access: String = "access-new",
        refresh: String = "refresh-new",
        expiresAtSeconds: Long = NOW_SECONDS + 900,
    ) = """{"session_id":"session-1","token":"$access","token_type":"Bearer","expires_at":$expiresAtSeconds,"refresh_token":"$refresh","refresh_expires_at":${NOW_SECONDS + 7_776_000}}"""

    @Test
    fun returnsValidCachedTokenWithoutNetwork() = runBlocking {
        val clock = FakeClock(NOW)
        val store = FakeTokenStore(tokens(access = "cached", clock = clock))
        val api = FakeRefreshApi()
        val manager = manager(store, clock, api)

        assertEquals("cached", manager.accessToken())
        assertTrue(manager.isSignedIn.value)
        assertTrue(api.calls.isEmpty())
    }

    @Test
    fun keepsDecryptedTokensInMemoryInsteadOfReloadingStore() = runBlocking {
        val clock = FakeClock(NOW)
        val store = FakeTokenStore(tokens(access = "cached", clock = clock))
        val manager = manager(store, clock, FakeRefreshApi())
        manager.ensureLoaded()
        assertEquals(1, store.loadCalls)

        assertEquals("cached", manager.accessToken())
        assertTrue(manager.hasSession())
        assertNotNull(manager.currentTokens())
        assertEquals("cached", manager.accessTokenLease()?.token)
        assertEquals(NOW + 10 * 60_000L, manager.accessTokenLease()?.expiresAtMillis)
        assertEquals(1, store.loadCalls)
    }

    @Test
    fun refreshSendsExpectedHttpRequestAndClearsPendingId() = runBlocking {
        val clock = FakeClock(NOW)
        val store = FakeTokenStore(tokens(expiresInMillis = 30_000L, clock = clock))
        server.enqueue(MockResponse().setBody(credentialBody()))
        val manager = manager(store, clock, OpenWebUiHttpApi(baseUrlProvider = { baseUrl }))

        assertEquals("access-new", manager.accessToken())
        assertEquals(1, server.requestCount)
        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/api/v1/auths/sessions/refresh", request.path)
        val body = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
        assertEquals("refresh-old", (body["refresh_token"] as JsonPrimitive).content)
        assertNotNull(body["request_id"])
        assertEquals("refresh-new", store.tokens?.refreshToken)
        assertEquals((NOW_SECONDS + 900) * 1000L, store.tokens?.accessExpiresAtMillis)
        assertNull(store.tokens?.pendingRefreshRequestId)
        assertTrue(manager.isSignedIn.value)
    }

    @Test
    fun concurrentRefreshesShareSingleRequestDeterministically() = runBlocking {
        val clock = FakeClock(NOW)
        val store = FakeTokenStore(tokens(expiresInMillis = 1_000L, clock = clock))
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val api = FakeRefreshApi { _, _ ->
            started.complete(Unit)
            release.await()
            credentials()
        }
        val manager = manager(store, clock, api)
        manager.ensureLoaded()

        val requests = List(5) {
            async(start = CoroutineStart.UNDISPATCHED) { manager.accessToken(forceRefresh = true) }
        }
        withTimeout(1_000) { started.await() }
        release.complete(Unit)
        val results = withTimeout(1_000) { requests.awaitAll() }

        assertEquals(List(5) { "access-new" }, results)
        assertEquals(1, api.calls.size)
    }

    @Test
    fun clearTokensDuringGatedRefreshWinsAndStaleWaitersResolveNull() = runBlocking {
        val clock = FakeClock(NOW)
        val store = FakeTokenStore(tokens(clock = clock))
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val api = FakeRefreshApi { _, _ ->
            started.complete(Unit)
            release.await()
            credentials(access = "rotated", refresh = "refresh-rotated")
        }
        val manager = manager(store, clock, api)

        val owner = async(start = CoroutineStart.UNDISPATCHED) {
            manager.accessToken(forceRefresh = true)
        }
        val waiters = List(2) {
            async(start = CoroutineStart.UNDISPATCHED) {
                manager.accessToken(forceRefresh = true)
            }
        }
        withTimeout(1_000) { started.await() }
        assertTrue(store.tokens?.pendingRefreshRequestId != null)

        manager.clearTokens()

        waiters.forEach { waiter ->
            assertNull(withTimeout(1_000) { waiter.await() })
        }
        assertNull(store.tokens)
        assertFalse(manager.isSignedIn.value)

        release.complete(Unit)
        assertNull(withTimeout(1_000) { owner.await() })
        assertNull(store.tokens)
        assertFalse(manager.isSignedIn.value)
    }

    @Test
    fun saveTokensDuringGatedRefreshWinsAndStaleWaitersResolveNull() = runBlocking {
        val clock = FakeClock(NOW)
        val store = FakeTokenStore(tokens(clock = clock))
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val api = FakeRefreshApi { _, _ ->
            started.complete(Unit)
            release.await()
            credentials(access = "rotated-old-session", refresh = "refresh-rotated")
        }
        val manager = manager(store, clock, api)

        val owner = async(start = CoroutineStart.UNDISPATCHED) {
            manager.accessToken(forceRefresh = true)
        }
        val waiter = async(start = CoroutineStart.UNDISPATCHED) {
            manager.accessToken(forceRefresh = true)
        }
        withTimeout(1_000) { started.await() }

        val newSession = tokens(
            access = "new-session-access",
            refresh = "new-session-refresh",
            sessionId = "session-2",
            clock = clock,
        )
        manager.saveTokens(newSession)

        assertNull(withTimeout(1_000) { waiter.await() })
        assertEquals(newSession, store.tokens)
        assertTrue(manager.isSignedIn.value)

        release.complete(Unit)
        assertNull(withTimeout(1_000) { owner.await() })
        assertEquals(newSession, store.tokens)
        assertTrue(manager.isSignedIn.value)
    }

    @Test
    fun saveTokensDuringGatedUnauthorizedRefreshPreventsClearingNewSession() = runBlocking {
        val clock = FakeClock(NOW)
        val store = FakeTokenStore(tokens(clock = clock))
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val api = FakeRefreshApi { _, _ ->
            started.complete(Unit)
            release.await()
            throw ApiException(401, "Invalid refresh token")
        }
        val manager = manager(store, clock, api)

        val owner = async(start = CoroutineStart.UNDISPATCHED) {
            manager.accessToken(forceRefresh = true)
        }
        withTimeout(1_000) { started.await() }
        val newSession = tokens(
            access = "new-session-access",
            refresh = "new-session-refresh",
            sessionId = "session-2",
            clock = clock,
        )
        manager.saveTokens(newSession)

        release.complete(Unit)
        assertNull(withTimeout(1_000) { owner.await() })
        assertEquals(newSession, store.tokens)
        assertTrue(manager.isSignedIn.value)
    }

    @Test
    fun requestIdIsStableAcrossRetrySurvivesNewInstanceAndChangesAfterRotation() = runBlocking {
        val clock = FakeClock(NOW)
        val store = FakeTokenStore(tokens(clock = clock))
        val api = FakeRefreshApi { _, _ -> throw IOException("network down") }
        val manager = manager(store, clock, api)

        assertNull(manager.accessToken(forceRefresh = true))
        assertEquals(1, api.calls.size)
        val firstRequestId = api.calls[0].requestId
        assertEquals("refresh-old", api.calls[0].refreshToken)
        assertEquals(firstRequestId, store.tokens?.pendingRefreshRequestId)
        assertNotNull(store.tokens)
        assertEquals("access-old", store.tokens?.accessToken)
        assertTrue(manager.isSignedIn.value)

        // Retrying the same refresh token after a transport failure reuses the pending id.
        assertNull(manager.accessToken(forceRefresh = true))
        assertEquals(2, api.calls.size)
        assertEquals(firstRequestId, api.calls[1].requestId)
        assertEquals("refresh-old", api.calls[1].refreshToken)
        assertEquals(firstRequestId, store.tokens?.pendingRefreshRequestId)

        // A brand-new TokenManager on the same store (process-death retry) reuses it too.
        api.onRefresh = { _, _ -> credentials(access = "access-2", refresh = "refresh-2") }
        val newManager = manager(store, clock, api)
        assertEquals("access-2", newManager.accessToken(forceRefresh = true))
        assertEquals(3, api.calls.size)
        assertEquals(firstRequestId, api.calls[2].requestId)
        assertEquals("refresh-old", api.calls[2].refreshToken)
        assertNull(store.tokens?.pendingRefreshRequestId)
        assertEquals("access-2", store.tokens?.accessToken)

        // The next rotation reserves a fresh request id.
        api.onRefresh = { _, _ -> credentials(access = "access-3", refresh = "refresh-3") }
        assertEquals("access-3", newManager.accessToken(forceRefresh = true))
        assertEquals(4, api.calls.size)
        assertEquals("refresh-2", api.calls[3].refreshToken)
        assertNotEquals(firstRequestId, api.calls[3].requestId)
        assertNull(store.tokens?.pendingRefreshRequestId)
        assertEquals("access-3", store.tokens?.accessToken)
    }

    @Test
    fun serverErrorKeepsTokensAndPendingRequestId() = runBlocking {
        val clock = FakeClock(NOW)
        val store = FakeTokenStore(tokens(clock = clock))
        val api = FakeRefreshApi { _, _ -> throw ApiException(500, "Server error") }
        val manager = manager(store, clock, api)

        assertNull(manager.accessToken(forceRefresh = true))
        assertNotNull(store.tokens)
        assertNotNull(store.tokens?.pendingRefreshRequestId)
        assertTrue(manager.isSignedIn.value)
    }

    @Test
    fun unauthorizedRefreshClearsTokensAndPendingId() = runBlocking {
        val clock = FakeClock(NOW)
        val store = FakeTokenStore(tokens(clock = clock))
        val api = FakeRefreshApi { _, _ -> throw ApiException(401, "Invalid refresh token") }
        val manager = manager(store, clock, api)

        assertNull(manager.accessToken(forceRefresh = true))
        assertNull(store.tokens)
        assertFalse(manager.isSignedIn.value)
        assertEquals(1, api.calls.size)
    }

    @Test
    fun onUnauthorizedSharesOneRefreshAndSkipsWhenTokenAlreadyRotated() = runBlocking {
        val clock = FakeClock(NOW)
        val store = FakeTokenStore(tokens(access = "old", clock = clock))
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val api = FakeRefreshApi { _, _ ->
            started.complete(Unit)
            release.await()
            credentials(access = "rotated", refresh = "refresh-2")
        }
        val manager = manager(store, clock, api)

        val calls = List(3) {
            async(start = CoroutineStart.UNDISPATCHED) { manager.onUnauthorized("old") }
        }
        withTimeout(1_000) { started.await() }
        release.complete(Unit)
        withTimeout(1_000) { calls.awaitAll() }

        assertEquals(1, api.calls.size)
        assertEquals("rotated", store.tokens?.accessToken)

        manager.onUnauthorized("old")
        assertEquals(1, api.calls.size)
        assertEquals("rotated", store.tokens?.accessToken)
    }

    @Test
    fun hasSessionReflectsStoredTokensEvenWhenAccessTokenExpired() = runBlocking {
        val clock = FakeClock(NOW)
        val store = FakeTokenStore(tokens(expiresInMillis = -60_000L, clock = clock))
        val manager = manager(store, clock, FakeRefreshApi())

        assertTrue(manager.hasSession())
        manager.clearTokens()
        assertFalse(manager.hasSession())
    }

    private class GatedTokenStore : TokenStore {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<AuthTokens?>()

        override suspend fun load(): AuthTokens? {
            started.complete(Unit)
            return release.await()
        }

        override suspend fun save(tokens: AuthTokens) = Unit
        override suspend fun clear() = Unit
    }

    private fun jwt(payload: String): String {
        val encoder = Base64.getUrlEncoder().withoutPadding()
        val header = encoder.encodeToString("""{"alg":"HS256","typ":"JWT"}""".toByteArray())
        val body = encoder.encodeToString(payload.toByteArray())
        return "$header.$body.signature"
    }

    @Test
    fun constructorReturnsBeforeSlowTokenLoadAndIsSignedInUpdatesAsynchronously() = runBlocking {
        val store = GatedTokenStore()
        val clock = FakeClock(NOW)
        val manager = manager(store, clock, FakeRefreshApi())

        assertFalse(manager.isSignedIn.value)
        withTimeout(1_000) { store.started.await() }
        assertFalse(manager.isSignedIn.value)
        val session = async { manager.hasSession() }
        delay(50)
        assertFalse(session.isCompleted)

        store.release.complete(tokens(clock = clock))
        assertTrue(withTimeout(1_000) { session.await() })
        withTimeout(1_000) { manager.ensureLoaded() }
        assertTrue(manager.isSignedIn.value)
    }

    @Test
    fun cancellingRefreshOwnerDoesNotFailConcurrentWaiter() = runBlocking {
        val clock = FakeClock(NOW)
        val store = FakeTokenStore(tokens(expiresInMillis = 1_000L, clock = clock))
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val api = FakeRefreshApi { _, _ ->
            started.complete(Unit)
            release.await()
            credentials()
        }
        val manager = manager(store, clock, api)

        val owner = async(start = CoroutineStart.UNDISPATCHED) {
            manager.accessToken(forceRefresh = true)
        }
        val waiter = async(start = CoroutineStart.UNDISPATCHED) {
            manager.accessToken(forceRefresh = true)
        }
        withTimeout(1_000) { started.await() }
        owner.cancel()

        release.complete(Unit)
        assertEquals("access-new", withTimeout(1_000) { waiter.await() })
        assertEquals("access-new", store.tokens?.accessToken)
        assertEquals(1, api.calls.size)
    }

    @Test
    fun refreshStoresLocalExpiryFromJwtLifetimeUnderClockSkew() = runBlocking {
        val clockAhead = FakeClock(NOW + 60 * 60_000L)
        val store = FakeTokenStore(tokens(expiresInMillis = 1_000L, clock = clockAhead))
        val accessToken = jwt("""{"iat":$NOW_SECONDS,"exp":${NOW_SECONDS + 900}}""")
        val api = FakeRefreshApi { _, _ ->
            credentials(access = accessToken, expiresAtSeconds = NOW_SECONDS + 900)
        }
        val manager = manager(store, clockAhead, api)

        assertEquals(accessToken, manager.accessToken())
        assertEquals(1, api.calls.size)
        assertEquals(clockAhead.now + 900_000L, store.tokens?.accessExpiresAtMillis)

        // Device clock ahead must not make the fresh token look expired and loop refreshes.
        assertEquals(accessToken, manager.accessToken())
        assertEquals(1, api.calls.size)
        assertTrue(manager.isSignedIn.value)

        val clockBehind = FakeClock(NOW - 60 * 60_000L)
        val behindStore = FakeTokenStore(tokens(expiresInMillis = 1_000L, clock = clockBehind))
        val behindManager = manager(behindStore, clockBehind, api)
        assertEquals(accessToken, behindManager.accessToken())
        assertEquals(2, api.calls.size)
        assertEquals(clockBehind.now + 900_000L, behindStore.tokens?.accessExpiresAtMillis)

        // Once the local lifetime elapses it refreshes even though the server epoch looks future.
        clockBehind.now += 901_000L
        assertEquals(accessToken, behindManager.accessToken())
        assertEquals(3, api.calls.size)
    }

    private companion object {
        const val NOW = 1_700_000_000_000L
        const val NOW_SECONDS = NOW / 1000
    }
}
