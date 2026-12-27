package com.openwebui.android.auth

/**
 * Supplies the current access token to native callers (share sends, reply watcher, polling) and
 * to the WebView bridge. Implementations refresh single-flight before expiry and on demand.
 */
interface TokenProvider {
    /** Returns a usable access token, refreshing it first if needed or if [forceRefresh] is true. */
    suspend fun accessToken(forceRefresh: Boolean = false): String?

    /** Call after an API call with [failedToken] returned 401. Triggers one shared refresh. */
    suspend fun onUnauthorized(failedToken: String? = null)

    /**
     * True when a stored session exists even if [accessToken] just failed transiently. Lets the
     * WebView bridge distinguish "signed out" from a temporary refresh network error.
     */
    suspend fun hasSession(): Boolean = false
}
