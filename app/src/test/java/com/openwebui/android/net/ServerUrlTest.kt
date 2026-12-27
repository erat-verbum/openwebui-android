package com.openwebui.android.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerUrlTest {
    @Test
    fun defaultsToHttpsAndStripsTrailingSlash() {
        assertEquals("https://chat.example.com", ServerUrl.normalize("chat.example.com"))
        assertEquals("https://chat.example.com", ServerUrl.normalize("  chat.example.com/  "))
        assertEquals("https://chat.example.com/openwebui", ServerUrl.normalize("https://chat.example.com/openwebui/"))
    }

    @Test
    fun keepsExplicitHttpAndPort() {
        assertEquals("http://192.168.1.10:8080", ServerUrl.normalize("http://192.168.1.10:8080/"))
    }

    @Test
    fun dropsQueryAndFragmentButKeepsBasePath() {
        assertEquals(
            "https://chat.example.com/openwebui",
            ServerUrl.normalize("https://chat.example.com/openwebui/?foo=bar#section"),
        )
    }

    @Test
    fun rejectsUserInfoAndNonHttpSchemes() {
        assertNull(ServerUrl.normalize("https://user:pass@chat.example.com"))
        assertNull(ServerUrl.normalize("https://user@chat.example.com"))
        assertNull(ServerUrl.normalize("ftp://chat.example.com"))
        assertNull(ServerUrl.normalize("ws://chat.example.com"))
        assertNull(ServerUrl.normalize("   "))
        assertNull(ServerUrl.normalize(null))
    }

    @Test
    fun localNetworkHttpAcceptsPrivateAndLoopbackRanges() {
        listOf(
            "http://localhost:8080",
            "http://my-server.local:8080",
            "http://127.0.0.1",
            "http://10.0.0.1",
            "http://10.255.255.254",
            "http://192.168.0.1",
            "http://192.168.255.254",
            "http://172.16.0.1",
            "http://172.31.255.254",
            "http://169.254.10.1",
            "http://100.64.0.1",
            "http://100.127.255.254",
            "http://[::1]:8080",
        ).forEach { url ->
            assertTrue("expected local: $url", ServerUrl.isLocalNetworkHttp(url))
        }
    }

    @Test
    fun localNetworkHttpRejectsPublicAndHttpsUrls() {
        listOf(
            "http://8.8.8.8",
            "http://chat.example.com",
            "http://172.15.0.1",
            "http://172.32.0.1",
            "http://192.169.0.1",
            "http://100.63.255.255",
            "http://100.128.0.1",
            "http://fcserver.example.com",
            "http://192.168.1.1.example.com",
            "https://localhost",
            "https://192.168.1.1",
            "https://chat.example.com",
        ).forEach { url ->
            assertFalse("expected not local: $url", ServerUrl.isLocalNetworkHttp(url))
        }
    }
}
