package com.openwebui.android.auth

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import java.util.Base64

internal const val FALLBACK_ACCESS_TOKEN_LIFETIME_SECONDS: Long = 15 * 60
private const val MAX_ACCESS_TOKEN_LIFETIME_SECONDS: Long = 7 * 24 * 60 * 60

/**
 * Returns the access token's lifetime in seconds from its `exp` and `iat` claims (both issued by
 * the server), or null when either claim is missing or the lifetime is not reasonable.
 */
fun jwtAccessTokenLifetimeSeconds(token: String): Long? {
    val payload = jwtPayload(token) ?: return null
    val exp = payload.epochSeconds("exp") ?: return null
    val iat = payload.epochSeconds("iat") ?: return null
    if (iat < 0 || exp <= iat) return null
    val lifetime = exp - iat
    return lifetime.takeIf { it <= MAX_ACCESS_TOKEN_LIFETIME_SECONDS }
}

/**
 * Local-clock expiry for an access token. Uses the server-issued JWT lifetime when available so
 * device clock skew cannot make tokens look expired (or fresh) for long; falls back to the server
 * `expires_at` epoch or a 15-minute lifetime from the local clock.
 */
fun localAccessTokenExpiryMillis(
    token: String,
    nowMillis: Long,
    serverExpiresAtSeconds: Long? = null,
): Long {
    val lifetime = jwtAccessTokenLifetimeSeconds(token)
    return when {
        lifetime != null -> nowMillis + lifetime * 1000L
        serverExpiresAtSeconds != null -> serverExpiresAtSeconds * 1000L
        else -> nowMillis + FALLBACK_ACCESS_TOKEN_LIFETIME_SECONDS * 1000L
    }
}

internal fun jwtClaimSeconds(token: String, claim: String): Long? =
    jwtPayload(token)?.epochSeconds(claim)

private fun jwtPayload(token: String): JsonObject? {
    return try {
        val parts = token.split('.')
        if (parts.size < 2 || parts[1].isEmpty()) {
            null
        } else {
            val payloadBytes = decodeBase64Url(parts[1])
            if (payloadBytes == null) {
                null
            } else {
                Json.parseToJsonElement(payloadBytes.decodeToString()) as? JsonObject
            }
        }
    } catch (_: Throwable) {
        null
    }
}

private fun JsonObject.epochSeconds(key: String): Long? {
    val primitive = this[key] as? JsonPrimitive ?: return null
    return primitive.longOrNull
        ?: primitive.doubleOrNull?.takeIf { it.isFinite() }?.toLong()
}

private fun decodeBase64Url(segment: String): ByteArray? = try {
    Base64.getUrlDecoder().decode(segment)
} catch (_: IllegalArgumentException) {
    try {
        val padded = segment + "=".repeat((4 - segment.length % 4) % 4)
        Base64.getUrlDecoder().decode(padded)
    } catch (_: IllegalArgumentException) {
        null
    }
}
