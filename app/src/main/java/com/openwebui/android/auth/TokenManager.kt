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
 * Owns the renewable session: keeps the decrypted tokens in memory, refreshes before expiry and
 * on 401, and shares a single in-flight refresh between concurrent callers (D3).
 *
 * Token storage is loaded asynchronously off the main thread once; [isSignedIn] starts false and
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
    private var cachedTokens: AuthTokens? = null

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
                    cachedTokens = tokens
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

    override suspend fun accessToken(forceRefresh: Boolean): String? =
        accessTokenLease(forceRefresh)?.token

    override suspend fun accessTokenLease(forceRefresh: Boolean): AccessTokenLease? {
        ensureLoaded()
        return getOrRefresh(forceRefresh = forceRefresh, failedToken = null)
    }

    override suspend fun onUnauthorized(failedToken: String?) {
        ensureLoaded()
        getOrRefresh(forceRefresh = true, failedToken = failedToken)
    }

    override suspend fun hasSession(): Boolean {
        ensureLoaded()
        return mutex.withLock {
            val hasSession = cachedTokens != null
            if (signedIn.value != hasSession) signedIn.value = hasSession
            hasSession
        }
    }

    suspend fun saveTokens(tokens: AuthTokens) {
        ensureLoaded()
        var stale: CompletableDeferred<String?>? = null
        var thrown: Throwable? = null
        try {
            mutex.withLock {
                generation++
                stale = inFlight
                inFlight = null
                tokenStore.save(tokens)
                cachedTokens = tokens
                signedIn.value = true
            }
        } catch (e: Throwable) {
            thrown = e
            if (e is CancellationException) throw e
        } finally {
            stale?.complete(null)
        }
        thrown?.let { throw it }
    }

    suspend fun clearTokens() {
        ensureLoaded()
        var stale: CompletableDeferred<String?>? = null
        var thrown: Throwable? = null
        try {
            mutex.withLock {
                generation++
                stale = inFlight
                inFlight = null
                cachedTokens = null
                signedIn.value = false
                tokenStore.clear()
            }
        } catch (e: Throwable) {
            thrown = e
            if (e is CancellationException) throw e
        } finally {
            stale?.complete(null)
        }
        thrown?.let { throw it }
    }

    suspend fun currentTokens(): AuthTokens? {
        ensureLoaded()
        return mutex.withLock { cachedTokens }
    }

    private suspend fun getOrRefresh(
        forceRefresh: Boolean,
        failedToken: String?,
    ): AccessTokenLease? {
        var owner = false
        var deferred: CompletableDeferred<String?>? = null
        var context: RefreshContext? = null
        var immediate: AuthTokens? = null

        mutex.withLock {
            val tokens = cachedTokens
            if (tokens == null) {
                signedIn.value = false
                return null
            }
            signedIn.value = true

            if (failedToken != null && tokens.accessToken != failedToken) {
                immediate = tokens
                return@withLock
            }
            val isFresh = clock.nowMillis() + REFRESH_MARGIN_MILLIS < tokens.accessExpiresAtMillis
            if (!forceRefresh && isFresh) {
                immediate = tokens
                return@withLock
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

        immediate?.let { return it.lease() }

        val shared = deferred ?: return null
        if (!owner) {
            val token = shared.await() ?: return null
            return mutex.withLock { cachedTokens?.takeIf { it.accessToken == token }?.lease() }
        }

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
        val token = shared.await() ?: return null
        return mutex.withLock { cachedTokens?.takeIf { it.accessToken == token }?.lease() }
    }

    private suspend fun performRefresh(context: RefreshContext): String? {
        val tokens = context.tokens
        val requestId = mutex.withLock {
            if (generation != context.generation) return null
            val current = cachedTokens ?: return null
            if (current.refreshToken != tokens.refreshToken || current.sessionId != tokens.sessionId) {
                return null
            }
            current.pendingRefreshRequestId ?: UUID.randomUUID().toString().also { newId ->
                val updated = current.copy(pendingRefreshRequestId = newId)
                tokenStore.save(updated)
                cachedTokens = updated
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
                    val current = cachedTokens
                    if (
                        current != null &&
                        current.refreshToken == tokens.refreshToken &&
                        current.accessToken == tokens.accessToken &&
                        current.sessionId == tokens.sessionId
                    ) {
                        tokenStore.save(updated)
                        cachedTokens = updated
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
                        val current = cachedTokens
                        if (
                            current != null &&
                            current.refreshToken == tokens.refreshToken &&
                            current.accessToken == tokens.accessToken &&
                            current.sessionId == tokens.sessionId
                        ) {
                            cachedTokens = null
                            generation++
                            signedIn.value = false
                            tokenStore.clear()
                        }
                    }
                }
            }
            null
        }
    }

    private fun AuthTokens.lease(): AccessTokenLease =
        AccessTokenLease(token = accessToken, expiresAtMillis = accessExpiresAtMillis)

    private data class RefreshContext(val tokens: AuthTokens, val generation: Long)

    private companion object {
        const val REFRESH_MARGIN_MILLIS = 60_000L
    }
}
