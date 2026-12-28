package com.openwebui.android.web

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerUrlsTest {
    @Test
    fun preservesPathPrefixAndTrailingSlash() {
        val base = normalizedBaseUrl("https://example.com/owui")
        assertEquals("https://example.com/owui/", base.toString())
        assertEquals("https://example.com", serverOrigin(base))
        assertEquals("https://example.com/owui/c/chat-1", chatUrl(base, "chat-1"))
    }

    @Test
    fun keepsNonDefaultPort() {
        val base = normalizedBaseUrl("http://192.168.1.5:8080")
        assertEquals("http://192.168.1.5:8080/", base.toString())
        assertEquals("http://192.168.1.5:8080", serverOrigin(base))
        assertEquals("http://192.168.1.5:8080/c/abc", chatUrl(base, "abc"))
    }

    @Test
    fun encodesChatIdAndDropsQueryAndFragment() {
        val base = normalizedBaseUrl("https://example.com/base/?x=1#frag")
        assertEquals("https://example.com/base/", base.toString())
        assertEquals(
            "https://example.com/base/c/a%2Fb%20c",
            chatUrl(base, "a/b c"),
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsNonHttpUrl() {
        normalizedBaseUrl("not a url")
    }

    @Test
    fun allowedBridgeSourceRequiresMainFrameAndServerOrigin() {
        val base = normalizedBaseUrl("https://example.com/owui")
        val origin = serverOrigin(base)

        assertTrue(isAllowedBridgeSource(true, origin, base))
        assertTrue(isAllowedBridgeSource(true, "https://example.com", base))
        assertTrue(isAllowedBridgeSource(true, "https://example.com:443", base))
        assertFalse(isAllowedBridgeSource(false, origin, base))
        assertFalse(isAllowedBridgeSource(true, "https://evil.example.com", base))
        assertFalse(isAllowedBridgeSource(true, "http://example.com", base))
        assertFalse(isAllowedBridgeSource(true, "https://example.com:8443", base))
        assertFalse(isAllowedBridgeSource(true, "https://example.com/owui", base))
        assertFalse(isAllowedBridgeSource(true, "https://example.com/?x=1", base))
        assertFalse(isAllowedBridgeSource(true, null, base))
        assertFalse(isAllowedBridgeSource(true, "", base))
        assertFalse(isAllowedBridgeSource(true, "null", base))
    }

    @Test
    fun allowedBridgeSourceMatchesNonDefaultPortAndScheme() {
        val base = normalizedBaseUrl("http://192.168.1.5:8080")

        assertTrue(isAllowedBridgeSource(true, "http://192.168.1.5:8080", base))
        assertFalse(isAllowedBridgeSource(true, "http://192.168.1.5", base))
        assertFalse(isAllowedBridgeSource(true, "https://192.168.1.5:8080", base))
    }

    @Test
    fun pathUnderBasePathHandlesRootAndSubpathDeployments() {
        val root = normalizedBaseUrl("https://example.com")
        assertTrue(isPathUnderBasePath("/", root))
        assertTrue(isPathUnderBasePath("/auth", root))
        assertTrue(isPathUnderBasePath("/c/chat-1", root))
        assertFalse(isPathUnderBasePath("", root))
        assertFalse(isPathUnderBasePath("relative", root))

        val subpath = normalizedBaseUrl("https://example.com/owui")
        assertTrue(isPathUnderBasePath("/owui", subpath))
        assertTrue(isPathUnderBasePath("/owui/", subpath))
        assertTrue(isPathUnderBasePath("/owui/c/chat-1", subpath))
        assertTrue(isPathUnderBasePath("/owui/auth", subpath))
        assertFalse(isPathUnderBasePath("/", subpath))
        assertFalse(isPathUnderBasePath("/auth", subpath))
        assertFalse(isPathUnderBasePath("/owui2", subpath))
        assertFalse(isPathUnderBasePath("/owui-other/x", subpath))
        assertFalse(isPathUnderBasePath("/openwebui/auth", subpath))
    }

    @Test
    fun urlUnderBasePathAlsoRequiresSameOrigin() {
        val base = normalizedBaseUrl("https://example.com/owui/")
        assertTrue(isUrlUnderBasePath("https://example.com/owui/c/1", base))
        assertTrue(isUrlUnderBasePath("https://example.com/owui", base))
        assertFalse(isUrlUnderBasePath("https://example.com/other", base))
        assertFalse(isUrlUnderBasePath("http://example.com/owui/c/1", base))
        assertFalse(isUrlUnderBasePath("https://evil.example.com/owui/c/1", base))
        assertFalse(isUrlUnderBasePath("https://example.com:8443/owui/c/1", base))
        assertFalse(isUrlUnderBasePath("javascript:alert(1)", base))
        assertFalse(isUrlUnderBasePath(null, base))
        assertFalse(isUrlUnderBasePath("", base))
    }

    @Test
    fun bridgeSourceRequiresPageUnderBasePathWhenPageUrlSupplied() {
        val base = normalizedBaseUrl("https://example.com/owui/")
        val origin = serverOrigin(base)

        assertTrue(
            isAllowedBridgeSource(true, origin, base, "https://example.com/owui/c/chat-1"),
        )
        assertTrue(isAllowedBridgeSource(true, origin, base, "https://example.com/owui/"))
        assertFalse(
            isAllowedBridgeSource(true, origin, base, "https://example.com/other/page"),
        )
        assertFalse(
            isAllowedBridgeSource(true, origin, base, "https://example.com/owui2/page"),
        )
        assertFalse(isAllowedBridgeSource(true, origin, base, "https://example.com/"))
        assertFalse(isAllowedBridgeSource(true, origin, base, "https://evil.example.com/owui/x"))
        assertFalse(isAllowedBridgeSource(true, origin, base, null))
        assertFalse(isAllowedBridgeSource(false, origin, base, "https://example.com/owui/c/1"))
        assertFalse(isAllowedBridgeSource(true, "https://evil.example.com", base, "https://example.com/owui/c/1"))
    }

    @Test
    fun bridgeSourcePageUrlAllowsAnyPathOnRootDeployment() {
        val base = normalizedBaseUrl("https://example.com")
        val origin = serverOrigin(base)

        assertTrue(isAllowedBridgeSource(true, origin, base, "https://example.com/"))
        assertTrue(isAllowedBridgeSource(true, origin, base, "https://example.com/c/chat-1"))
        assertFalse(isAllowedBridgeSource(true, origin, base, "https://evil.example.com/c/chat-1"))
        assertFalse(isAllowedBridgeSource(true, origin, base, "http://example.com/c/chat-1"))
    }

    @Test
    fun nativeWebBridgeRequiresBothWebMessageListenerAndDocumentStart() {
        assertTrue(supportsNativeWebBridge(true, true))
        assertFalse(supportsNativeWebBridge(true, false))
        assertFalse(supportsNativeWebBridge(false, true))
        assertFalse(supportsNativeWebBridge(false, false))
    }
    @Test
    fun sameWebPageMatchesOriginAndPathIgnoringSlashQueryAndFragment() {
        assertTrue(isSameWebPage("https://example.com/c/chat-1", "https://example.com/c/chat-1"))
        assertTrue(isSameWebPage("https://example.com/c/chat-1/", "https://example.com/c/chat-1"))
        assertTrue(
            isSameWebPage(
                "https://example.com/c/chat-1?tab=1#top",
                "https://example.com/c/chat-1",
            ),
        )
        assertTrue(
            isSameWebPage(
                "https://example.com/owui/c/chat-1",
                "https://example.com/owui/c/chat-1",
            ),
        )
        assertFalse(isSameWebPage("https://example.com/c/chat-1", "https://example.com/c/chat-2"))
        assertFalse(isSameWebPage("https://example.com/c/chat-1", "https://evil.example.com/c/chat-1"))
        assertFalse(isSameWebPage("http://example.com/c/chat-1", "https://example.com/c/chat-1"))
        assertFalse(isSameWebPage("https://example.com:8443/c/chat-1", "https://example.com/c/chat-1"))
        assertFalse(isSameWebPage(null, "https://example.com/c/chat-1"))
        assertFalse(isSameWebPage("not a url", "https://example.com/c/chat-1"))
    }

}
