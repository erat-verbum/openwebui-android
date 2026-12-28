package com.openwebui.android.net

import com.openwebui.android.auth.TokenProvider
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

class FreshChatModelResolverTest {
    private lateinit var server: MockWebServer
    private lateinit var baseUrl: String

    private class FakeTokenProvider(var token: String? = "token-1") : TokenProvider {
        var unauthorizedCalls = 0

        override suspend fun accessToken(forceRefresh: Boolean): String? = token

        override suspend fun onUnauthorized(failedToken: String?) {
            unauthorizedCalls++
            if (failedToken == token) token = "token-2"
        }
    }

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        baseUrl = server.url("/").toString().trimEnd('/')
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun resolver(provider: TokenProvider): FreshChatModelResolver {
        val api = OpenWebUiHttpApi(baseUrlProvider = { baseUrl })
        return FreshChatModelResolver(api, provider, baseUrlProvider = { baseUrl })
    }

    private fun model(id: String, hidden: Boolean = false) =
        if (hidden) """{"id":"$id","info":{"meta":{"hidden":true}}}"""
        else """{"id":"$id","info":{"meta":{}}}"""

    @Test
    fun resolvesUserPreferenceThenConfigThenModelsPerCall() = runBlocking {
        val provider = FakeTokenProvider()
        val resolver = resolver(provider)

        server.enqueue(MockResponse().setBody("""{"ui":{"models":["pref-model"]}}"""))
        server.enqueue(MockResponse().setBody("""{"default_models":"cfg-a, cfg-b","fallback_default_models":"fb-a"}"""))
        server.enqueue(MockResponse().setBody("""{"data":[${model("pref-model")},${model("cfg-a")},${model("hidden", true)}]}"""))

        assertEquals(FreshChatSelection("pref-model"), resolver.resolve())
        val settingsRequest = server.takeRequest()
        assertEquals("/api/v1/users/user/settings", settingsRequest.path)
        assertEquals("Bearer token-1", settingsRequest.getHeader("Authorization"))
        assertEquals("/api/config", server.takeRequest().path)
        assertEquals("/api/v1/models", server.takeRequest().path)

        // A second call refetches everything and never caches the previous answer.
        server.enqueue(MockResponse().setBody("""{"ui":{"models":[]}}"""))
        server.enqueue(MockResponse().setBody("""{"default_models":["cfg-b"],"fallback_default_models":"fb-a"}"""))
        server.enqueue(MockResponse().setBody("""{"data":[${model("pref-model")},${model("cfg-b")}]}"""))

        assertEquals(FreshChatSelection("cfg-b"), resolver.resolve())
    }

    @Test
    fun continuesWhenPreferenceEndpointFails(): Unit = runBlocking {
        server.enqueue(MockResponse().setResponseCode(403).setBody("""{"detail":"Forbidden"}"""))
        server.enqueue(MockResponse().setBody("""{"default_models":"cfg-a","fallback_default_models":""}"""))
        server.enqueue(MockResponse().setBody("""{"data":[${model("cfg-a")},${model("other")}]}"""))

        assertEquals(FreshChatSelection("cfg-a"), resolver(provider = FakeTokenProvider()).resolve())
        server.takeRequest()
        server.takeRequest()
        server.takeRequest()
    }

    @Test
    fun retriesOnceOn401UsingTokenProvider() = runBlocking {
        val provider = FakeTokenProvider()
        server.enqueue(MockResponse().setBody("""{}"""))
        server.enqueue(MockResponse().setBody("""{}"""))
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"detail":"Invalid token"}"""))
        server.enqueue(MockResponse().setBody("""{"data":[${model("fallback")}]}"""))

        assertEquals(FreshChatSelection("fallback"), resolver(provider).resolve())
        assertEquals(1, provider.unauthorizedCalls)
        server.takeRequest()
        server.takeRequest()
        server.takeRequest()
        val retried = server.takeRequest()
        assertEquals("Bearer token-2", retried.getHeader("Authorization"))
    }

    @Test
    fun returnsNullWhenModelsFail() = runBlocking {
        server.enqueue(MockResponse().setBody("""{}"""))
        server.enqueue(MockResponse().setBody("""{}"""))
        server.enqueue(MockResponse().setResponseCode(500).setBody("""{"detail":"Server error"}"""))

        assertNull(resolver(FakeTokenProvider()).resolve())
    }

    @Test
    fun retriesOn401WithAuthenticationFailedDetail() = runBlocking {
        val provider = FakeTokenProvider()
        server.enqueue(MockResponse().setBody("""{}"""))
        server.enqueue(
            MockResponse().setResponseCode(401)
                .setBody("""{"detail":"Authentication failed. Sign in again."}"""),
        )
        server.enqueue(MockResponse().setBody("""{}"""))
        server.enqueue(MockResponse().setBody("""{"data":[${model("fallback")}]}"""))

        assertEquals(FreshChatSelection("fallback"), resolver(provider).resolve())
        assertEquals(1, provider.unauthorizedCalls)
        server.takeRequest()
        server.takeRequest()
        val retried = server.takeRequest()
        assertEquals("Bearer token-2", retried.getHeader("Authorization"))
        server.takeRequest()
        Unit
    }

    @Test
    fun handlesMalformedConfigAndModelsAndNullHiddenMeta() = runBlocking {
        server.enqueue(MockResponse().setBody("""{}"""))
        server.enqueue(MockResponse().setBody("not json"))
        server.enqueue(
            MockResponse().setBody(
                """{"data":[{"id":"null-hidden","info":{"meta":{"hidden":null}}},{"id":"hidden","info":{"meta":{"hidden":true}}}]}""",
            ),
        )
        assertEquals(FreshChatSelection("null-hidden"), resolver(FakeTokenProvider()).resolve())
        repeat(3) { server.takeRequest() }

        server.enqueue(MockResponse().setBody("""{}"""))
        server.enqueue(MockResponse().setBody("""{}"""))
        server.enqueue(MockResponse().setBody("""{"data":"nope"}"""))
        assertNull(resolver(FakeTokenProvider()).resolve())
        repeat(3) { server.takeRequest() }

        server.enqueue(MockResponse().setBody("""{}"""))
        server.enqueue(MockResponse().setBody("""{}"""))
        server.enqueue(MockResponse().setBody("""not json"""))
        assertNull(resolver(FakeTokenProvider()).resolve())
    }

    @Test
    fun resolvesWebSearchDefaultFromModelAndConfig() = runBlocking {
        val provider = FakeTokenProvider()
        val resolver = resolver(provider)

        server.enqueue(MockResponse().setBody("""{"ui":{"models":["pref-model"]}}"""))
        server.enqueue(
            MockResponse().setBody(
                """{"default_models":"pref-model","features":{"enable_web_search":true,"enable_web_search_confirmation":false}}""",
            ),
        )
        server.enqueue(
            MockResponse().setBody(
                """{"data":[{"id":"pref-model","info":{"meta":{"capabilities":{"web_search":true},"defaultFeatureIds":["web_search"]}}}]}""",
            ),
        )

        assertEquals(
            FreshChatSelection("pref-model", webSearchByDefault = true),
            resolver.resolve(),
        )
    }

    @Test
    fun resolvesWebSearchAlwaysSettingWhenServerAllowsAndModelCapable() = runBlocking {
        val provider = FakeTokenProvider()
        val resolver = resolver(provider)

        server.enqueue(MockResponse().setBody("""{"ui":{"webSearch":"always"}}"""))
        server.enqueue(
            MockResponse().setBody(
                """{"default_models":"m","features":{"enable_web_search":true}}""",
            ),
        )
        server.enqueue(MockResponse().setBody("""{"data":[{"id":"m","info":{"meta":{}}}]}"""))

        assertEquals(FreshChatSelection("m", webSearchByDefault = true), resolver.resolve())
    }

    @Test
    fun returnsNullWithoutToken() = runBlocking {
        assertNull(resolver(FakeTokenProvider(token = null)).resolve())
        assertEquals(0, server.requestCount)
    }
}
