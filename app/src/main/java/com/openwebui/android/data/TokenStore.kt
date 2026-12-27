package com.openwebui.android.data

/**
 * The app's renewable Open WebUI session (D3). Tokens are never logged.
 * [accessExpiresAtMillis] and [refreshExpiresAtMillis] are epoch milliseconds.
 */
data class AuthTokens(
    val accessToken: String,
    val refreshToken: String,
    val sessionId: String,
    val accessExpiresAtMillis: Long,
    val refreshExpiresAtMillis: Long,
    /**
     * request_id reserved for the next rotation of [refreshToken]. Persisted so a retry after
     * process death reuses it and the server can recover the already-rotated session (D3).
     */
    val pendingRefreshRequestId: String? = null,
)

interface TokenStore {
    suspend fun load(): AuthTokens?
    suspend fun save(tokens: AuthTokens)
    suspend fun clear()
}
