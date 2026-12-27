package com.openwebui.android.web

import com.openwebui.android.auth.jwtClaimSeconds
import com.openwebui.android.auth.jwtAccessTokenLifetimeSeconds

const val FALLBACK_ACCESS_TOKEN_LIFETIME_SECONDS: Long = 15 * 60

/**
 * Reads the `exp` claim from a JWT access token (epoch seconds). The signature is not verified;
 * this is only used to tell the web UI when to ask native for a refreshed token.
 */
fun jwtExpiryEpochSeconds(token: String): Long? = jwtClaimSeconds(token, "exp")

/**
 * Expiry (epoch seconds on the local clock) reported to the web UI. Uses the token's issued
 * lifetime (`exp - iat`) so device clock skew cannot make it look expired immediately or fresh
 * far past the server deadline. Falls back to a future raw `exp`, otherwise 15 minutes from
 * [nowMillis].
 */
fun accessTokenExpiresAtSeconds(
    token: String,
    nowMillis: Long,
    fallbackLifetimeSeconds: Long = FALLBACK_ACCESS_TOKEN_LIFETIME_SECONDS,
): Long {
    val nowSeconds = nowMillis / 1000
    val lifetime = jwtAccessTokenLifetimeSeconds(token)
    if (lifetime != null) return nowSeconds + lifetime
    val exp = jwtExpiryEpochSeconds(token)
    val iat = jwtClaimSeconds(token, "iat")
    return if (iat == null && exp != null && exp > nowSeconds) exp else nowSeconds + fallbackLifetimeSeconds
}
