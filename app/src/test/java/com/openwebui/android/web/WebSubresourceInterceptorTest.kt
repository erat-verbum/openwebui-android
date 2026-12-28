package com.openwebui.android.web

import com.openwebui.android.auth.TokenProvider
import okhttp3.HttpUrl
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class WebSubresourceInterceptorTest {
    private class FakeTokenProvider(
        var token: String? = "token-1",
        var refreshedToken: String? = null,
    ) : TokenProvider {
        val unauthorizedCalls = mutableListOf<String?>()

        override suspend fun accessToken(forceRefresh: Boolean): String? = token

        override suspend fun onUnauthorized(failedToken: String?) {
            unauthorizedCalls += failedToken
            if (refreshedToken != null) token = refreshedToken
        }

        override suspend fun hasSession(): Boolean = token != null
    }

    private lateinit var server: MockWebServer
    private lateinit var baseUrl: HttpUrl
    private lateinit var provider: FakeTokenProvider
    private lateinit var interceptor: WebSubresourceInterceptor

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        baseUrl = normalizedBaseUrl(server.url("/owui/").toString())
        provider = FakeTokenProvider()
        interceptor = WebSubresourceInterceptor(baseUrl, provider)
    }

    @After
    fun tearDown() {
        interceptor.close()
        server.shutdown()
    }

    @Test
    fun interceptsSubresourceWithBearerSafeHeadersAndStreamsBody() {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/plain; charset=utf-8")
                .setHeader("X-Custom", "value")
                .setBody("hello subresource"),
        )
        val url = server.url("/owui/api/file.txt")

        val response = interceptor.intercept(
            url,
            "GET",
            isForMainFrame = false,
            headers = mapOf(
                "Referer" to "https://example.com/owui/c/1",
                "Range" to "bytes=0-4",
                "Accept" to "text/plain",
                "User-Agent" to "TestAgent/1",
                "If-None-Match" to "\"etag\"",
                "If-Modified-Since" to "Wed, 21 Oct 2015 07:28:00 GMT",
                "Cache-Control" to "no-cache",
                "Host" to "evil.example.com",
                "Accept-Encoding" to "br",
                "Connection" to "keep-alive",
                "Content-Length" to "12",
            ),
        )

        assertNotNull(response)
        response!!
        assertEquals(200, response.statusCode)
        assertEquals("text/plain", response.mimeType)
        assertEquals("utf-8", response.encoding)
        assertEquals("OK", response.reasonPhrase)
        val responseHeaderNames = response.responseHeaders.orEmpty().keys
        assertTrue(response.responseHeaders.orEmpty().any { it.key.equals("X-Custom", true) && it.value == "value" })
        assertFalse(responseHeaderNames.any { it.equals("Content-Length", true) })
        assertFalse(responseHeaderNames.any { it.equals("Transfer-Encoding", true) })
        val body = response.data.bufferedReader(Charsets.UTF_8).use { it.readText() }
        assertEquals("hello subresource", body)

        val recorded = server.takeRequest()
        assertEquals("Bearer token-1", recorded.getHeader("Authorization"))
        assertEquals("https://example.com/owui/c/1", recorded.getHeader("Referer"))
        assertEquals("bytes=0-4", recorded.getHeader("Range"))
        assertEquals("text/plain", recorded.getHeader("Accept"))
        assertEquals("TestAgent/1", recorded.getHeader("User-Agent"))
        assertEquals("\"etag\"", recorded.getHeader("If-None-Match"))
        assertEquals("Wed, 21 Oct 2015 07:28:00 GMT", recorded.getHeader("If-Modified-Since"))
        assertEquals("no-cache", recorded.getHeader("Cache-Control"))
        assertFalse(recorded.getHeader("Accept-Encoding")?.contains("br") == true)
    }

    @Test
    fun excludesMainFrameNonGetCrossOriginOutsideBaseAndExistingAuthorization() {
        val url = server.url("/owui/api/image.png")

        assertFalse(interceptor.shouldIntercept(url, "GET", isForMainFrame = true, emptyMap()))
        assertFalse(interceptor.shouldIntercept(url, "POST", isForMainFrame = false, emptyMap()))
        assertFalse(
            interceptor.shouldIntercept(
                server.url("/other/api/image.png"),
                "GET",
                isForMainFrame = false,
                emptyMap(),
            ),
        )
        assertFalse(
            interceptor.shouldIntercept(
                server.url("/owui2/api/image.png"),
                "GET",
                isForMainFrame = false,
                emptyMap(),
            ),
        )
        assertFalse(
            interceptor.shouldIntercept(
                baseUrl.newBuilder().host("evil.example.com").build(),
                "GET",
                isForMainFrame = false,
                emptyMap(),
            ),
        )
        assertFalse(
            interceptor.shouldIntercept(
                baseUrl.newBuilder().scheme("https").build(),
                "GET",
                isForMainFrame = false,
                emptyMap(),
            ),
        )
        assertFalse(
            interceptor.shouldIntercept(
                url,
                "GET",
                isForMainFrame = false,
                mapOf("authorization" to "Bearer page-token"),
            ),
        )
        assertFalse(
            "Static assets stay with the WebView",
            interceptor.shouldIntercept(
                server.url("/owui/assets/image.png"),
                "GET",
                isForMainFrame = false,
                emptyMap(),
            ),
        )
        assertTrue(interceptor.shouldIntercept(url, "GET", isForMainFrame = false, emptyMap()))
        assertTrue(interceptor.shouldIntercept(url, "HEAD", isForMainFrame = false, emptyMap()))

        assertNull(interceptor.intercept(url, "GET", isForMainFrame = true, emptyMap()))
        assertNull(interceptor.intercept(url, "POST", isForMainFrame = false, emptyMap()))
        assertNull(interceptor.intercept(baseUrl.newBuilder().host("evil.example.com").build(), "GET", false, emptyMap()))
        assertEquals(0, server.requestCount)
    }

    @Test
    fun returnsNullWhenNoTokenAvailable() {
        provider.token = null
        val url = server.url("/owui/api/avatar.png")

        assertNull(interceptor.intercept(url, "GET", isForMainFrame = false, emptyMap()))
        assertEquals(0, server.requestCount)
    }

    @Test
    fun refreshesAndRetriesOnceOn401() {
        provider.token = "old-token"
        provider.refreshedToken = "new-token"
        server.enqueue(MockResponse().setResponseCode(401))
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody("""{"ok":true}"""),
        )
        val url = server.url("/owui/api/file")

        val response = interceptor.intercept(url, "GET", isForMainFrame = false, emptyMap())

        assertNotNull(response)
        response!!
        assertEquals(200, response.statusCode)
        assertEquals("application/json", response.mimeType)
        assertEquals("utf-8", response.encoding)
        assertEquals("""{"ok":true}""", response.data.bufferedReader().use { it.readText() })
        assertEquals(listOf("old-token"), provider.unauthorizedCalls)
        assertEquals(2, server.requestCount)
        assertEquals("Bearer old-token", server.takeRequest().getHeader("Authorization"))
        assertEquals("Bearer new-token", server.takeRequest().getHeader("Authorization"))
    }

    @Test
    fun doesNotRetryWhenRefreshYieldsNoDifferentToken() {
        provider.token = "same-token"
        provider.refreshedToken = null
        server.enqueue(MockResponse().setResponseCode(401))
        val url = server.url("/owui/api/file")

        val response = interceptor.intercept(url, "GET", isForMainFrame = false, emptyMap())

        assertNotNull(response)
        assertEquals(401, response!!.statusCode)
        response.data.close()
        assertEquals(listOf("same-token"), provider.unauthorizedCalls)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun doesNotFollowRedirectsToAnotherOrigin() {
        val other = MockWebServer()
        other.start()
        try {
            server.enqueue(
                MockResponse()
                    .setResponseCode(302)
                    .setHeader("Location", other.url("/owui/api/target").toString()),
            )
            val url = server.url("/owui/api/redirecting")

            val response = interceptor.intercept(url, "GET", isForMainFrame = false, emptyMap())

            assertNull(response)
            assertEquals(1, server.requestCount)
            assertEquals(0, other.requestCount)
        } finally {
            other.shutdown()
        }
    }

    @Test
    fun parsesContentTypeAndFiltersHopByHopHeaders() {
        assertEquals("text/html" to "utf-8", parseContentType("text/html; charset=utf-8"))
        assertEquals("application/json" to "utf-8", parseContentType("application/json"))
        assertEquals("image/png" to null, parseContentType("image/png"))
        assertEquals("application/octet-stream" to null, parseContentType(null))
        assertEquals("application/octet-stream" to null, parseContentType("not a mime type"))
        assertEquals("text/plain" to "iso-8859-1", parseContentType("text/plain; charset=iso-8859-1"))

        assertTrue(isSkippedRequestHeader("Host"))
        assertTrue(isSkippedRequestHeader("accept-encoding"))
        assertTrue(isSkippedRequestHeader("Authorization"))
        assertTrue(isSkippedRequestHeader("Content-Length"))
        assertFalse(isSkippedRequestHeader("Range"))
        assertTrue(isSkippedResponseHeader("Content-Encoding"))
        assertTrue(isSkippedResponseHeader("Content-Length"))
        assertTrue(isSkippedResponseHeader("Transfer-Encoding"))
        assertFalse(isSkippedResponseHeader("Content-Type"))
        assertTrue(isApiPathUnderBasePath("/api/v1/files/x", normalizedBaseUrl("https://example.com/")))
        assertTrue(isApiPathUnderBasePath("/owui/api/v1/files/x", normalizedBaseUrl("https://example.com/owui/")))
        assertFalse(isApiPathUnderBasePath("/owui/_app/immutable/x.js", normalizedBaseUrl("https://example.com/owui/")))
        assertFalse(isApiPathUnderBasePath("/owui/apiary/x", normalizedBaseUrl("https://example.com/owui/")))
    }
}
