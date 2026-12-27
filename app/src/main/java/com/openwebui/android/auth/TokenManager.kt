package com.openwebui.android.auth

import com.openwebui.android.core.Clock
import com.openwebui.android.data.AuthTokens
import com.openwebui.android.data.TokenStore
import com.openwebui.android.net.OpenWebUiHttpApi
import com.openwebui.android.net.isUnauthorizedError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID

/**
 * Owns the renewable session: returns cached tokens, refreshes before expiry and on 401,
 * and shares a single in-flight refresh between concurrent callers (D3).
 *
 * Token storage is loaded asynchronously off the main thread; [isSignedIn] starts false and
 * flips once loading completes. Suspend callers can await [ensureLoaded] or simply call any of
 * the token methods, which wait for loading first.
 */
class TokenManager(
    private val tokenStore: TokenStore,
    private val clock: Clock,
    private val api: OpenWebUiHttpApi,
) : TokenProvider {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private val loaded = CompletableDeferred<Unit>()
    private var inFlight: CompletableDeferred<String?>? = null
    private var generation: Long = 0L

    private val signedIn = MutableStateFlow(false)
    val isSignedIn: StateFlow<Boolean> = signedIn.asStateFlow()

    init {
        scope.launch {
            try {
                val tokens = try {
                    tokenStore.load()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
                mutex.withLock {
                    signedIn.value = tokens != null
                }
            } finally {
                loaded.complete(Unit)
            }
        }
    }

    /** Waits for the initial encrypted token load to finish; cancellable by the caller. */
    suspend fun ensureLoaded() {
        loaded.await()
    }

    override suspend fun accessToken(forceRefresh: Boolean): String? {
        ensureLoaded()
        return getOrRefresh(forceRefresh = forceRefresh, failedToken = null)
    }

    override suspend fun onUnauthorized(failedToken: String?) {
        ensureLoaded()
        getOrRefresh(forceRefresh = true, failedToken = failedToken)
    }

    override suspend fun hasSession(): Boolean {
        ensureLoaded()
        return mutex.withLock { tokenStore.load() != null }
    }

    suspend fun saveTokens(tokens: AuthTokens) {
        ensureLoaded()
        var stale: CompletableDeferred<String?>? = null
        mutex.withLock {
            generation++
            stale = inFlight
            inFlight = null
            tokenStore.save(tokens)
            signedIn.value = true
        }
        stale?.complete(null)
    }

    suspend fun clearTokens() {
        ensureLoaded()
        var stale: CompletableDeferred<String?>? = null
        mutex.withLock {
            generation++
            stale = inFlight
            inFlight = null
            tokenStore.clear()
            signedIn.value = false
        }
        stale?.complete(null)
    }

    suspend fun currentTokens(): AuthTokens? {
        ensureLoaded()
        return mutex.withLock { tokenStore.load() }
    }

    private suspend fun getOrRefresh(forceRefresh: Boolean, failedToken: String?): String? {
        var owner = false
        var deferred: CompletableDeferred<String?>? = null
        var context: RefreshContext? = null

        mutex.withLock {
            val tokens = tokenStore.load()
            if (tokens == null) {
                signedIn.value = false
                return null
            }
            signedIn.value = true

            if (failedToken != null && tokens.accessToken != failedToken) {
                return tokens.accessToken
            }
            val isFresh = clock.nowMillis() + REFRESH_MARGIN_MILLIS < tokens.accessExpiresAtMillis
            if (!forceRefresh && isFresh) {
                return tokens.accessToken
            }

            val existing = inFlight
            if (existing != null) {
                deferred = existing
            } else {
                val created = CompletableDeferred<String?>()
                inFlight = created
                deferred = created
                context = RefreshContext(tokens = tokens, generation = generation)
                owner = true
            }
        }

        val shared = deferred ?: return null
        if (!owner) return shared.await()

        val refreshContext = context ?: return null
        // The refresh runs in a manager-owned scope so cancelling the caller that happened to
        // start it does not cancel the HTTP call or fail other callers waiting on the same refresh.
        scope.launch {
            var result: String? = null
            try {
                result = performRefresh(refreshContext)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                result = null
            } finally {
                mutex.withLock {
                    if (inFlight === shared) inFlight = null
                }
                shared.complete(result)
            }
        }
        return shared.await()
    }

    private suspend fun performRefresh(context: RefreshContext): String? {
        val tokens = context.tokens
        val requestId = mutex.withLock {
            if (generation != context.generation) return null
            val current = tokenStore.load() ?: return null
            if (current.refreshToken != tokens.refreshToken || current.sessionId != tokens.sessionId) {
                return null
            }
            current.pendingRefreshRequestId ?: UUID.randomUUID().toString().also { newId ->
                tokenStore.save(current.copy(pendingRefreshRequestId = newId))
                newId
            }
        }
        return try {
            val credentials = api.refresh(tokens.refreshToken, requestId)
            val updated = AuthTokens(
                accessToken = credentials.token,
                refreshToken = credentials.refreshToken,
                sessionId = credentials.sessionId,
                accessExpiresAtMillis = localAccessTokenExpiryMillis(
                    token = credentials.token,
                    nowMillis = clock.nowMillis(),
                    serverExpiresAtSeconds = credentials.expiresAtSeconds,
                ),
                refreshExpiresAtMillis = credentials.refreshExpiresAtSeconds * 1000L,
                pendingRefreshRequestId = null,
            )
            var applied = false
            mutex.withLock {
                if (generation == context.generation) {
                    val current = tokenStore.load()
                    if (
                        current != null &&
                        current.refreshToken == tokens.refreshToken &&
                        current.accessToken == tokens.accessToken &&
                        current.sessionId == tokens.sessionId
                    ) {
                        tokenStore.save(updated)
                        signedIn.value = true
                        applied = true
                    }
                }
            }
            if (applied) updated.accessToken else null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (isUnauthorizedError(e)) {
                mutex.withLock {
                    if (generation == context.generation) {
                        val current = tokenStore.load()
                        if (
                            current != null &&
                            current.refreshToken == tokens.refreshToken &&
                            current.accessToken == tokens.accessToken &&
                            current.sessionId == tokens.sessionId
                        ) {
                            tokenStore.clear()
                            generation++
                            signedIn.value = false
                        }
                    }
                }
            }
            null
        }
    }

    private data class RefreshContext(val tokens: AuthTokens, val generation: Long)

    private companion object {
        const val REFRESH_MARGIN_MILLIS = 60_000L
    }
}
