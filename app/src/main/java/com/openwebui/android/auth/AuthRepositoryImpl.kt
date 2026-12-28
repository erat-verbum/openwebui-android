package com.openwebui.android.auth

import com.openwebui.android.core.Clock
import com.openwebui.android.core.SystemClock
import com.openwebui.android.data.AuthTokens
import com.openwebui.android.data.SettingsStore
import com.openwebui.android.net.ApiException
import com.openwebui.android.net.OpenWebUiHttpApi
import com.openwebui.android.net.ServerUrl
import com.openwebui.android.net.SessionCredentials
import com.openwebui.android.net.SignInHttpResult
import com.openwebui.android.net.isUnauthorizedError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.coroutineContext

class AuthRepositoryImpl(
    private val api: OpenWebUiHttpApi,
    private val tokenManager: TokenManager,
    private val settingsStore: SettingsStore,
    private val baseUrlProvider: suspend () -> String?,
    private val browserTimeoutMillis: Long = DEFAULT_BROWSER_TIMEOUT_MILLIS,
    private val clock: Clock = SystemClock,
) : AuthRepository {
    override val isSignedIn: StateFlow<Boolean> = tokenManager.isSignedIn

    override suspend fun awaitLoaded(): Boolean {
        tokenManager.ensureLoaded()
        return tokenManager.isSignedIn.value
    }

    override suspend fun signIn(email: String, password: String): SignInOutcome {
        val baseUrl = resolveBaseUrl() ?: return SignInOutcome.Failed("Set the server address first.")
        return try {
            val result = api.signIn(email.trim(), password, baseUrl)
            mapSignInResult(result, baseUrl)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            SignInOutcome.Failed(authErrorMessage(e))
        }
    }

    override suspend fun verifyMfa(challengeToken: String, code: String, recovery: Boolean): SignInOutcome {
        val baseUrl = resolveBaseUrl() ?: return SignInOutcome.Failed("Set the server address first.")
        return try {
            val result = api.verifyMfa(challengeToken, code, recovery, baseUrl)
            mapSignInResult(result, baseUrl)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            SignInOutcome.Failed(mfaErrorMessage(e))
        }
    }

    override suspend fun startBrowserSignIn(): Result<BrowserSignIn> {
        val baseUrl = resolveBaseUrl()
            ?: return Result.failure(IOException("Set the server address first."))
        val socket = try {
            ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        } catch (e: IOException) {
            return Result.failure(IOException("Could not start browser sign-in.", e))
        }
        return try {
            val redirectUri = "http://127.0.0.1:${socket.localPort}/callback"
            val state = randomUrlToken(32)
            val verifier = randomUrlToken(48)
            val challenge = pkceChallenge(verifier)
            val sessionId = api.requestBrowserSession(
                name = SESSION_NAME,
                redirectUri = redirectUri,
                state = state,
                codeChallenge = challenge,
                baseUrl = baseUrl,
            )
            Result.success(
                LoopbackBrowserSignIn(
                    authorizationUrl = "$baseUrl/auth/sessions/$sessionId",
                    socket = socket,
                    expectedState = state,
                    sessionId = sessionId,
                    codeVerifier = verifier,
                    redirectUri = redirectUri,
                    baseUrl = baseUrl,
                    timeoutMillis = browserTimeoutMillis,
                    api = api,
                    tokenManager = tokenManager,
                    clock = clock,
                ),
            )
        } catch (e: CancellationException) {
            runCatching { socket.close() }
            throw e
        } catch (e: Exception) {
            runCatching { socket.close() }
            val failure = when (e) {
                is ApiException -> when (e.statusCode) {
                    401 -> IOException(
                        e.detail ?: "This server requires an existing session for browser sign-in.",
                        e,
                    )
                    403 -> IOException(
                        e.detail?.trim()?.takeIf { it.isNotEmpty() }
                            ?: "This server does not allow browser sign-in for this account.",
                        e,
                    )
                    404, 405 -> IOException(SESSION_ENDPOINT_UNSUPPORTED_MESSAGE, e)
                    else -> e
                }
                is IOException -> IOException("Could not reach the server. Check the address and connection.", e)
                else -> IOException("Could not start browser sign-in.", e)
            }
            Result.failure(failure)
        }
    }

    override suspend fun signOut() {
        try {
            revokeSessionBestEffort()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Revoking is best effort; local state is always cleared.
        } finally {
            withContext(NonCancellable) {
                try {
                    tokenManager.clearTokens()
                } finally {
                    settingsStore.clearExceptServer()
                }
            }
        }
    }

    override suspend fun clearLocalTokens() {
        withContext(NonCancellable) { tokenManager.clearTokens() }
    }

    private suspend fun revokeSessionBestEffort() {
        val baseUrl = resolveBaseUrl()
        val accessToken = tokenManager.accessToken()
        val sessionId = tokenManager.currentTokens()?.sessionId
        if (baseUrl == null || accessToken == null || sessionId == null) return
        try {
            api.revokeSession(accessToken, sessionId, baseUrl)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (isUnauthorizedError(e)) {
                tokenManager.onUnauthorized(accessToken)
                val refreshed = tokenManager.accessToken()
                if (refreshed != null) {
                    try {
                        api.revokeSession(refreshed, sessionId, baseUrl)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // Revoking is best effort.
                    }
                }
            }
        }
    }


    private suspend fun resolveBaseUrl(): String? = ServerUrl.normalize(baseUrlProvider())

    private suspend fun mapSignInResult(result: SignInHttpResult, baseUrl: String): SignInOutcome =
        when (result) {
            is SignInHttpResult.Tokens -> createSession(result.token, baseUrl)
            is SignInHttpResult.MfaChallenge -> when (result.nextStep) {
                "verify" -> SignInOutcome.MfaRequired(
                    challengeToken = result.challengeToken,
                    expiresInSeconds = result.expiresInSeconds,
                    recovery = false,
                    message = null,
                )
                "enroll" -> SignInOutcome.Failed(
                    "Finish setting up two-factor authentication in your browser, then sign in here.",
                )
                "recover" -> SignInOutcome.Failed(
                    "Use browser sign-in to reset two-factor authentication.",
                )
                else -> SignInOutcome.Failed(
                    "Complete two-factor authentication in your browser, then sign in here.",
                )
            }
            is SignInHttpResult.Pending -> SignInOutcome.PendingApproval(
                "Your account is waiting for administrator approval.",
            )
        }

    private suspend fun createSession(shortLivedToken: String, baseUrl: String): SignInOutcome {
        return try {
            val credentials = api.createSession(
                accessToken = shortLivedToken,
                name = SESSION_NAME,
                baseUrl = baseUrl,
            )
            tokenManager.saveTokens(credentials.toAuthTokens(clock.nowMillis()))
            SignInOutcome.SignedIn
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            SignInOutcome.Failed(sessionCreationErrorMessage(e))
        }
    }

    private fun authErrorMessage(error: Throwable): String {
        if (error is ApiException) {
            val detail = error.detail?.trim()?.takeIf { it.isNotEmpty() }
            if (error.statusCode == 403 && detail != null && isBrowserSignInDetail(detail)) {
                return BROWSER_SIGN_IN_MESSAGE
            }
            if (detail == null) {
                when (error.statusCode) {
                    400, 401 -> return "Incorrect email or password."
                    403 -> return "Sign-in is not allowed for this account."
                    429 -> return "Too many attempts. Try again shortly."
                    503 -> return "Authentication is temporarily unavailable. Try again shortly."
                }
            }
        }
        return friendlyErrorMessage(error)
    }

    private fun sessionCreationErrorMessage(error: Throwable): String {
        if (error is ApiException && (error.statusCode == 404 || error.statusCode == 405)) {
            return SESSION_ENDPOINT_UNSUPPORTED_MESSAGE
        }
        return authErrorMessage(error)
    }

    private fun isBrowserSignInDetail(detail: String): Boolean {
        val normalized = detail.trim().lowercase().trimEnd('.')
        return normalized == "reauthentication_required" ||
            normalized.contains("reauthentication") ||
            normalized.contains("reauth") ||
            normalized.contains("browser session") ||
            normalized.contains("browser sign-in") ||
            normalized.contains("sign in with browser") ||
            normalized.contains("human session") ||
            normalized.contains("single sign-on") ||
            normalized.contains("sso")
    }

    private fun mfaErrorMessage(error: Throwable): String {
        if (error is ApiException && error.detail == null) {
            when (error.statusCode) {
                400, 401 -> return "The code was not accepted. Please try again."
                429 -> return "Too many attempts. Try again shortly."
            }
        }
        return friendlyErrorMessage(error)
    }

    private class LoopbackBrowserSignIn(
        override val authorizationUrl: String,
        private val socket: ServerSocket,
        private val expectedState: String,
        private val sessionId: String,
        private val codeVerifier: String,
        private val redirectUri: String,
        private val baseUrl: String,
        private val timeoutMillis: Long,
        private val api: OpenWebUiHttpApi,
        private val tokenManager: TokenManager,
        private val clock: Clock,
    ) : BrowserSignIn {
        private val cancelled = AtomicBoolean(false)
        private val connectionLock = Any()
        private var activeConnection: Socket? = null

        override fun cancel() {
            if (cancelled.compareAndSet(false, true)) {
                closeSockets()
            }
        }

        override suspend fun awaitCallback(): SignInOutcome {
            if (cancelled.get()) return SignInOutcome.Failed(CANCELLED_MESSAGE)
            val cancellationHandle = coroutineContext[Job]?.invokeOnCompletion { cause ->
                if (cause != null) closeSockets()
            }
            val callback = try {
                withContext(Dispatchers.IO) { awaitCallbackBlocking() }
            } catch (e: CancellationException) {
                closeSockets()
                throw e
            } catch (e: SocketTimeoutException) {
                CallbackParseResult.Failed(TIMEOUT_MESSAGE)
            } catch (e: IOException) {
                CallbackParseResult.Failed(
                    if (cancelled.get()) CANCELLED_MESSAGE
                    else "Sign-in was cancelled or failed. Please try again.",
                )
            } finally {
                cancellationHandle?.dispose()
                closeSockets()
            }

            val code = when (callback) {
                is CallbackParseResult.Accepted -> callback.code
                is CallbackParseResult.Failed -> return SignInOutcome.Failed(callback.message)
                CallbackParseResult.Ignore -> return SignInOutcome.Failed("Sign-in was not completed.")
            }
            if (cancelled.get()) return SignInOutcome.Failed(CANCELLED_MESSAGE)
            return try {
                val credentials = api.exchangeBrowserSession(
                    sessionId = sessionId,
                    code = code,
                    codeVerifier = codeVerifier,
                    redirectUri = redirectUri,
                    baseUrl = baseUrl,
                )
                if (cancelled.get()) return SignInOutcome.Failed(CANCELLED_MESSAGE)
                tokenManager.saveTokens(credentials.toAuthTokens(clock.nowMillis()))
                if (cancelled.get()) {
                    tokenManager.clearTokens()
                    return SignInOutcome.Failed(CANCELLED_MESSAGE)
                }
                SignInOutcome.SignedIn
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                SignInOutcome.Failed(friendlyErrorMessage(e))
            }
        }

        private fun awaitCallbackBlocking(): CallbackParseResult {
            val deadlineNanos = System.nanoTime() + timeoutMillis * 1_000_000L
            while (true) {
                if (cancelled.get()) return CallbackParseResult.Failed(CANCELLED_MESSAGE)
                val remainingNanos = deadlineNanos - System.nanoTime()
                if (remainingNanos <= 0) throw SocketTimeoutException()
                val remainingMillis = (remainingNanos / 1_000_000L).coerceAtLeast(1L)
                socket.soTimeout = remainingMillis.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                val client = try {
                    socket.accept()
                } catch (e: SocketTimeoutException) {
                    if (cancelled.get()) return CallbackParseResult.Failed(CANCELLED_MESSAGE)
                    throw e
                } catch (e: IOException) {
                    if (cancelled.get()) return CallbackParseResult.Failed(CANCELLED_MESSAGE)
                    throw e
                }
                if (!trackConnection(client)) {
                    runCatching { client.close() }
                    return CallbackParseResult.Failed(CANCELLED_MESSAGE)
                }
                try {
                    val readTimeoutMillis = minOf(remainingMillis, ACCEPTED_READ_TIMEOUT_MILLIS)
                        .coerceAtLeast(1L)
                        .coerceAtMost(Int.MAX_VALUE.toLong())
                        .toInt()
                    client.soTimeout = readTimeoutMillis
                    val target = LoopbackCallback.readRequestTarget(client.getInputStream())
                    when (val parsed = LoopbackCallback.parseCallbackTarget(target, expectedState)) {
                        CallbackParseResult.Ignore -> Unit
                        is CallbackParseResult.Accepted -> {
                            runCatching {
                                LoopbackCallback.writeCallbackResponse(client.getOutputStream(), success = true)
                            }
                            return parsed
                        }
                        is CallbackParseResult.Failed -> {
                            runCatching {
                                LoopbackCallback.writeCallbackResponse(client.getOutputStream(), success = false)
                            }
                            return parsed
                        }
                    }
                } catch (e: SocketTimeoutException) {
                    if (System.nanoTime() >= deadlineNanos) throw SocketTimeoutException()
                    // Ignore idle preconnect/unrelated connections and keep waiting.
                } catch (e: IOException) {
                    if (cancelled.get()) return CallbackParseResult.Failed(CANCELLED_MESSAGE)
                    if (System.nanoTime() >= deadlineNanos) throw SocketTimeoutException()
                    // Ignore broken/unrelated connections and keep waiting.
                } finally {
                    clearConnection(client)
                }
            }
        }

        private fun trackConnection(client: Socket): Boolean = synchronized(connectionLock) {
            if (cancelled.get()) return false
            activeConnection = client
            true
        }

        private fun clearConnection(client: Socket) {
            synchronized(connectionLock) {
                if (activeConnection === client) activeConnection = null
            }
            runCatching { client.close() }
        }

        private fun closeSockets() {
            val active = synchronized(connectionLock) {
                val current = activeConnection
                activeConnection = null
                current
            }
            runCatching { active?.close() }
            runCatching { socket.close() }
        }
    }

    private companion object {
        const val SESSION_NAME = OpenWebUiHttpApi.SESSION_NAME
        const val DEFAULT_BROWSER_TIMEOUT_MILLIS = 5 * 60_000L
        const val ACCEPTED_READ_TIMEOUT_MILLIS = 500L
        const val CANCELLED_MESSAGE = "Sign-in was cancelled."
        const val TIMEOUT_MESSAGE = "Timed out waiting for browser sign-in. Please try again."
        const val BROWSER_SIGN_IN_MESSAGE =
            "This server requires extra verification. Use \"Sign in with browser\" to continue."
        const val SESSION_ENDPOINT_UNSUPPORTED_MESSAGE =
            "This server does not support app sign-in. Update Open WebUI or use \"Sign in with browser\"."
        val secureRandom = SecureRandom()

        fun SessionCredentials.toAuthTokens(nowMillis: Long): AuthTokens = AuthTokens(
            accessToken = token,
            refreshToken = refreshToken,
            sessionId = sessionId,
            accessExpiresAtMillis = localAccessTokenExpiryMillis(token, nowMillis, expiresAtSeconds),
            refreshExpiresAtMillis = refreshExpiresAtSeconds * 1000L,
        )

        fun randomUrlToken(byteCount: Int): String {
            val bytes = ByteArray(byteCount)
            secureRandom.nextBytes(bytes)
            return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        }

        fun pkceChallenge(verifier: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII))
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
        }
    }
}

private fun friendlyErrorMessage(error: Throwable): String = when (error) {
    is ApiException -> error.message?.takeIf { it.isNotBlank() } ?: "The server returned an error."
    is IOException -> "Could not reach the server. Check the address and connection."
    else -> "Something went wrong. Please try again."
}
