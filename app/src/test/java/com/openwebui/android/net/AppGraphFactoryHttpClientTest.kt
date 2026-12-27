package com.openwebui.android.net

import com.openwebui.android.di.AppGraphFactory
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class AppGraphFactoryHttpClientTest {
    @Test
    fun createsClientWithExplicitTimeoutsAndNoRedirects() {
        val client = AppGraphFactory.createHttpClient()
        assertEquals(15_000, client.connectTimeoutMillis)
        assertEquals(60_000, client.readTimeoutMillis)
        assertEquals(60_000, client.writeTimeoutMillis)
        assertFalse(client.followRedirects)
        assertFalse(client.followSslRedirects)
    }

    @Test
    fun rejectsPublicPlainHttpBeforeConnecting() {
        val client = AppGraphFactory.createHttpClient()
        val error = assertThrows(IOException::class.java) {
            client.newCall(Request.Builder().url("http://example.com/api/version").build()).execute()
        }
        assertTrue(error.message.orEmpty().contains("Plain HTTP"))
    }

    @Test
    fun allowsLocalNetworkPlainHttp() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("{}"))
            server.start()
            val client = AppGraphFactory.createHttpClient()
            client.newCall(Request.Builder().url(server.url("/api/version")).build()).execute().use {
                assertEquals(200, it.code)
            }
        }
    }
}
