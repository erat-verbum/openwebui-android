package com.openwebui.android.web

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AuthRecoveryTest {
    @Test
    fun detectsAuthPageOnRootDeployment() {
        val base = normalizedBaseUrl("https://example.com")

        assertTrue(isAuthPageUrl("https://example.com/auth", base))
        assertTrue(isAuthPageUrl("https://example.com/auth?redirect=%2F", base))
        assertTrue(isAuthPageUrl("https://example.com/auth/", base))
        assertFalse(isAuthPageUrl("https://example.com/", base))
        assertFalse(isAuthPageUrl("https://example.com/authx", base))
        assertFalse(isAuthPageUrl("https://example.com/auth/sessions/1", base))
        assertFalse(isAuthPageUrl("https://evil.example.com/auth", base))
        assertFalse(isAuthPageUrl("http://example.com/auth", base))
        assertFalse(isAuthPageUrl(null, base))
        assertFalse(isAuthPageUrl("", base))
    }

    @Test
    fun detectsAuthPageUnderBasePathOnly() {
        val base = normalizedBaseUrl("https://example.com/owui/")

        assertTrue(isAuthPageUrl("https://example.com/owui/auth", base))
        assertTrue(isAuthPageUrl("https://example.com/owui/auth?state=logout", base))
        assertTrue(isAuthPageUrl("https://example.com/owui/auth/", base))
        assertFalse(isAuthPageUrl("https://example.com/auth", base))
        assertFalse(isAuthPageUrl("https://example.com/owui/auth/sessions/abc", base))
        assertFalse(isAuthPageUrl("https://example.com/owui2/auth", base))
        assertFalse(isAuthPageUrl("https://example.com/owui/c/chat-1", base))
        assertFalse(isAuthPageUrl("https://example.com/owui/authentication", base))
    }

    @Test
    fun backoffStartsAtTwoSecondsAndCapsAtThirtySeconds() {
        assertEquals(2_000L, nextAuthRecoveryDelayMillis(0))
        assertEquals(4_000L, nextAuthRecoveryDelayMillis(1))
        assertEquals(8_000L, nextAuthRecoveryDelayMillis(2))
        assertEquals(16_000L, nextAuthRecoveryDelayMillis(3))
        assertEquals(30_000L, nextAuthRecoveryDelayMillis(4))
        assertEquals(30_000L, nextAuthRecoveryDelayMillis(5))
        assertEquals(30_000L, nextAuthRecoveryDelayMillis(50))
        assertEquals(2_000L, nextAuthRecoveryDelayMillis(-1))
    }

    @Test
    fun recoveryRequiresAuthPageSessionAndLiveController() {
        val base = normalizedBaseUrl("https://example.com/owui/")

        assertTrue(
            shouldRecoverAuthSession(
                "https://example.com/owui/auth",
                base,
                hasSession = true,
                destroyed = false,
            ),
        )
        assertFalse(
            shouldRecoverAuthSession(
                "https://example.com/owui/auth",
                base,
                hasSession = false,
                destroyed = false,
            ),
        )
        assertFalse(
            shouldRecoverAuthSession(
                "https://example.com/owui/auth",
                base,
                hasSession = true,
                destroyed = true,
            ),
        )
        assertFalse(
            shouldRecoverAuthSession(
                "https://example.com/owui/c/chat-1",
                base,
                hasSession = true,
                destroyed = false,
            ),
        )
        assertFalse(
            shouldRecoverAuthSession(
                "https://example.com/auth",
                base,
                hasSession = true,
                destroyed = false,
            ),
        )
    }
}
