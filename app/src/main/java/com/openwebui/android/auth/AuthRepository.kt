package com.openwebui.android.auth

import kotlinx.coroutines.flow.StateFlow

sealed interface SignInOutcome {
    data object SignedIn : SignInOutcome

    /** The server asked for an authenticator (or recovery) code before issuing a session. */
    data class MfaRequired(
        val challengeToken: String,
        val expiresInSeconds: Int? = null,
        val recovery: Boolean = false,
        val message: String? = null,
    ) : SignInOutcome

    /** Account exists but is waiting for admin approval. */
    data class PendingApproval(val message: String? = null) : SignInOutcome

    data class Failed(val message: String) : SignInOutcome
}

/** An in-progress browser fallback sign-in (D3), started when direct session creation is refused. */
interface BrowserSignIn {
    val authorizationUrl: String

    /** Waits for the loopback redirect and exchanges the code. */
    suspend fun awaitCallback(): SignInOutcome

    fun cancel()
}

interface AuthRepository {
    val isSignedIn: StateFlow<Boolean>

    /**
     * Waits for stored tokens to finish loading from encrypted storage and returns whether a
     * session exists. Safe to call on startup before [isSignedIn] flips for the first time.
     */
    suspend fun awaitLoaded(): Boolean = isSignedIn.value

    suspend fun signIn(email: String, password: String): SignInOutcome
    suspend fun verifyMfa(challengeToken: String, code: String, recovery: Boolean = false): SignInOutcome

    /** Starts the loopback PKCE browser flow (D3 fallback). */
    suspend fun startBrowserSignIn(): Result<BrowserSignIn>

    /**
     * Signs out on the server (revokes session) and clears tokens and local preferences except
     * the server address and its compatibility status (R3). Network failure still clears local state.
     */
    suspend fun signOut()

    /** Clears only the locally stored tokens (used for interrupted sign-out recovery). */
    suspend fun clearLocalTokens()
}
