package com.openwebui.android.auth

/** A usable access token together with its local-clock expiry when known. */
data class AccessTokenLease(
    val token: String,
    val expiresAtMillis: Long?,
)

/**
 * Supplies the current access token to native callers (share sends, reply watcher, polling) and
 * to the WebView bridge. Implementations refresh single-flight before expiry and on demand.
 */
interface TokenProvider {
    /** Returns a usable access token, refreshing it first if needed or if [forceRefresh] is true. */
    suspend fun accessToken(forceRefresh: Boolean = false): String?

    /**
     * Returns a usable access token and its local expiry in milliseconds when available.
     * Defaults to [accessToken] without an expiry for lightweight fakes.
     */
    suspend fun accessTokenLease(forceRefresh: Boolean = false): AccessTokenLease? =
        accessToken(forceRefresh)?.let { AccessTokenLease(it, null) }

    /** Call after an API call with [failedToken] returned 401. Triggers one shared refresh. */
    suspend fun onUnauthorized(failedToken: String? = null)

    /**
     * True when a stored session exists even if [accessToken] just failed transiently. Lets the
     * WebView bridge distinguish "signed out" from a temporary refresh network error.
     */
    suspend fun hasSession(): Boolean = false
}
