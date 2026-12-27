package com.openwebui.android.auth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class LoopbackCallbackTest {
    @Test
    fun acceptsValidCallbackWithMatchingState() {
        assertEquals(
            CallbackParseResult.Accepted("code-123"),
            LoopbackCallback.parseCallbackTarget("/callback?code=code-123&state=state-1", "state-1"),
        )
    }

    @Test
    fun ignoresEmptyAndUnrelatedPaths() {
        listOf(
            null,
            "",
            "   ",
            "/",
            "/favicon.ico",
            "/callback/extra",
            "/callbackx?code=1&state=s",
            "not-a-request-target",
        ).forEach { target ->
            assertEquals("target=$target", CallbackParseResult.Ignore, LoopbackCallback.parseCallbackTarget(target, "s"))
        }
    }

    @Test
    fun reportsOauthErrorFromCallback() {
        assertEquals(
            CallbackParseResult.Failed("Access denied by user"),
            LoopbackCallback.parseCallbackTarget(
                "/callback?error=access_denied&error_description=Access%20denied%20by%20user&state=s",
                "s",
            ),
        )
        assertEquals(
            CallbackParseResult.Failed("access_denied"),
            LoopbackCallback.parseCallbackTarget("/callback?error=access_denied&state=s", "s"),
        )
        assertEquals(
            CallbackParseResult.Failed("Sign-in was not completed."),
            LoopbackCallback.parseCallbackTarget("/callback?error=&state=s", "s"),
        )
    }

    @Test
    fun requiresMatchingStateBeforeAcceptingCodeOrError() {
        assertEquals(
            CallbackParseResult.Ignore,
            LoopbackCallback.parseCallbackTarget("/callback?error=access_denied", "expected"),
        )
        assertEquals(
            CallbackParseResult.Ignore,
            LoopbackCallback.parseCallbackTarget("/callback?error=access_denied&state=wrong", "expected"),
        )
        assertEquals(
            CallbackParseResult.Ignore,
            LoopbackCallback.parseCallbackTarget("/callback?code=code-123&state=wrong", "expected"),
        )
        assertEquals(
            CallbackParseResult.Ignore,
            LoopbackCallback.parseCallbackTarget("/callback?code=code-123", "expected"),
        )
        assertEquals(
            CallbackParseResult.Failed("Sign-in was not completed."),
            LoopbackCallback.parseCallbackTarget("/callback?state=expected", "expected"),
        )
        assertEquals(
            CallbackParseResult.Failed("Sign-in was not completed."),
            LoopbackCallback.parseCallbackTarget("/callback?code=&state=expected", "expected"),
        )
    }

    @Test
    fun rejectsAbsoluteFormAndOtherHosts() {
        listOf(
            "http://127.0.0.1:1234/callback?code=code-123&state=s",
            "https://127.0.0.1/callback?code=code-123&state=s",
            "http://evil.example/callback?code=code-123&state=s",
            "//evil.example/callback?code=code-123&state=s",
        ).forEach { target ->
            assertEquals("target=$target", CallbackParseResult.Ignore, LoopbackCallback.parseCallbackTarget(target, "s"))
        }
    }

    @Test
    fun readsRequestTargetAndIgnoresMalformedRequests() {
        val request = "GET /callback?code=code-1&state=s HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n"
        assertEquals(
            "/callback?code=code-1&state=s",
            LoopbackCallback.readRequestTarget(ByteArrayInputStream(request.toByteArray())),
        )
        assertNull(LoopbackCallback.readRequestTarget(ByteArrayInputStream(ByteArray(0))))
        assertNull(LoopbackCallback.readRequestTarget(ByteArrayInputStream("INVALID\r\n\r\n".toByteArray())))
        assertNull(LoopbackCallback.readRequestTarget(ByteArrayInputStream("GET \r\n\r\n".toByteArray())))
    }

    @Test
    fun ignoresOversizedRequestLinesAndHeaders() {
        val hugeHeader = "GET /callback?code=code-1&state=s HTTP/1.1\r\nX-Huge: " +
            "a".repeat(9_000) + "\r\n\r\n"
        assertNull(LoopbackCallback.readRequestTarget(ByteArrayInputStream(hugeHeader.toByteArray())))

        val hugeRequestLine = "GET /callback?code=code-1&state=" + "a".repeat(9_000) + " HTTP/1.1\r\n\r\n"
        assertNull(LoopbackCallback.readRequestTarget(ByteArrayInputStream(hugeRequestLine.toByteArray())))
    }

    @Test
    fun writesSuccessAndFailureResponses() {
        val success = ByteArrayOutputStream()
        LoopbackCallback.writeCallbackResponse(success, success = true)
        val successText = success.toString(Charsets.UTF_8.name())
        assertTrue(successText.startsWith("HTTP/1.1 200 OK"))
        assertTrue(successText.contains("Sign-in complete"))

        val failure = ByteArrayOutputStream()
        LoopbackCallback.writeCallbackResponse(failure, success = false)
        val failureText = failure.toString(Charsets.UTF_8.name())
        assertTrue(failureText.startsWith("HTTP/1.1 400 Bad Request"))
        assertTrue(failureText.contains("Sign-in was not completed"))
    }
}
