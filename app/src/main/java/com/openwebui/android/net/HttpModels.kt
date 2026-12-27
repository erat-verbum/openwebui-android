package com.openwebui.android.net

import java.io.IOException

/** HTTP/API failure with a user-readable message. Never includes credentials or tokens. */
class ApiException(
    val statusCode: Int?,
    message: String,
    val detail: String? = null,
) : IOException(message)

/**
 * The chat does not exist or is no longer accessible. Open WebUI reports this as HTTP 401 with a
 * "not found" detail, so callers must not treat it as an expired bearer token.
 */
class ChatNotFoundException(message: String) : IOException(message)

/** True when [error] (or a cause) is a 401 authentication failure that a token refresh can fix. */
fun isUnauthorizedError(error: Throwable): Boolean {
    var current: Throwable? = error
    var depth = 0
    while (current != null && depth < 8) {
        if (current is ApiException && current.statusCode == 401 && current !is ChatNotFoundException) return true
        current = current.cause
        depth++
    }
    return false
}

/** Renewable session credentials returned by session create/refresh/exchange. */
data class SessionCredentials(
    val sessionId: String,
    val token: String,
    val expiresAtSeconds: Long,
    val refreshToken: String,
    val refreshExpiresAtSeconds: Long,
)

sealed interface SignInHttpResult {
    data class Tokens(val token: String, val expiresAtSeconds: Long?) : SignInHttpResult

    data class MfaChallenge(
        val nextStep: String,
        val challengeToken: String,
        val expiresInSeconds: Int?,
    ) : SignInHttpResult

    data class Pending(val message: String? = null) : SignInHttpResult
}
