package com.openwebui.android.web

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.Base64

class TokenExpiryTest {
    private fun jwt(payload: String): String {
        val encoder = Base64.getUrlEncoder().withoutPadding()
        val header = encoder.encodeToString("""{"alg":"HS256","typ":"JWT"}""".toByteArray())
        val body = encoder.encodeToString(payload.toByteArray())
        return "$header.$body.signature"
    }

    @Test
    fun readsExpClaimFromJwtPayload() {
        val token = jwt("""{"sub":"user-1","exp":1700000600}""")
        assertEquals(1700000600L, jwtExpiryEpochSeconds(token))
    }

    @Test
    fun readsExpClaimFromPaddedPayload() {
        val encoder = Base64.getUrlEncoder()
        val header = encoder.encodeToString("""{"alg":"HS256"}""".toByteArray())
        val body = encoder.encodeToString("""{"exp":1700000600}""".toByteArray())
        val token = "$header.$body.sig"
        assertEquals(1700000600L, jwtExpiryEpochSeconds(token))
    }

    @Test
    fun returnsNullForMissingOrMalformedExp() {
        assertNull(jwtExpiryEpochSeconds(jwt("""{"sub":"user-1"}""")))
        assertNull(jwtExpiryEpochSeconds(jwt("""{"exp":"soon"}""")))
        assertNull(jwtExpiryEpochSeconds(jwt("[]")))
        assertNull(jwtExpiryEpochSeconds("not-a-jwt"))
        assertNull(jwtExpiryEpochSeconds("a.!!!.c"))
        assertNull(jwtExpiryEpochSeconds(""))
    }

    @Test
    fun usesFutureExpAsExpiresAt() {
        val token = jwt("""{"exp":1700000600}""")
        assertEquals(
            1700000600L,
            accessTokenExpiresAtSeconds(token, nowMillis = 1_700_000_000_000L),
        )
    }

    @Test
    fun fallsBackToFifteenMinutesWhenExpMissingOrPast() {
        val now = 1_700_000_000_000L
        assertEquals(1_700_000_900L, accessTokenExpiresAtSeconds("opaque-token", now))
        val expired = jwt("""{"exp":1699999999}""")
        assertEquals(1_700_000_900L, accessTokenExpiresAtSeconds(expired, now))
    }

    @Test
    fun usesJwtLifetimeForLocalExpiryUnderClockSkew() {
        val token = jwt("""{"iat":1700000000,"exp":1700000900}""")
        val ahead = 1_700_003_600_000L
        assertEquals(1_700_004_500L, accessTokenExpiresAtSeconds(token, ahead))
        val behind = 1_699_996_400_000L
        assertEquals(1_699_997_300L, accessTokenExpiresAtSeconds(token, behind))
    }

    @Test
    fun invalidJwtLifetimeFallsBackSafely() {
        val now = 1_700_000_000_000L
        val reversed = jwt("""{"iat":1700000900,"exp":1700000000}""")
        assertEquals(1_700_000_900L, accessTokenExpiresAtSeconds(reversed, now))
        val absurd = jwt("""{"iat":0,"exp":999999999999}""")
        assertEquals(1_700_000_900L, accessTokenExpiresAtSeconds(absurd, now))
    }
}
