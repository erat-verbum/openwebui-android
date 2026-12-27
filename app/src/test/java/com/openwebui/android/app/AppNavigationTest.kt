package com.openwebui.android.app

import com.openwebui.android.core.IntentExtras
import com.openwebui.android.data.AppSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AppNavigationTest {
    @Test
    fun initialDestinationChoosesSetupSignInOrChat() {
        assertEquals(AppDestination.SETUP, initialDestination(AppSettings(serverUrl = null), false))
        assertEquals(AppDestination.SETUP, initialDestination(AppSettings(serverUrl = ""), true))
        assertEquals(
            AppDestination.SIGN_IN,
            initialDestination(AppSettings(serverUrl = "https://chat.example.com"), false),
        )
        assertEquals(
            AppDestination.CHAT,
            initialDestination(AppSettings(serverUrl = "https://chat.example.com"), true),
        )
        // D2: unsupported servers still open chat through Open WebUI's browser login.
        assertEquals(
            AppDestination.CHAT,
            initialDestination(
                AppSettings(serverUrl = "https://chat.example.com", nativeFeaturesAvailable = false),
                false,
            ),
        )
    }

    @Test
    fun parsesChatDeepLink() {
        assertEquals(DeepLink.Chat("abc-123"), parseDeepLink("openwebui-android://chat/abc-123"))
        assertEquals(DeepLink.Chat("abc-123"), parseDeepLink("openwebui-android://chat/abc-123/"))
        assertEquals(DeepLink.Chat("a b"), parseDeepLink("openwebui-android://chat/a%20b"))
    }

    @Test
    fun chatUriEncodesChatIdAndRoundTrips() {
        assertEquals("openwebui-android://chat/abc-123", IntentExtras.chatUri("abc-123"))
        assertEquals("openwebui-android://chat/a%20b", IntentExtras.chatUri("a b"))

        for (chatId in listOf(
            "abc-123",
            "a b",
            "a/b",
            "a%20b",
            "a+b",
            "café",
        )) {
            assertEquals(DeepLink.Chat(chatId), parseDeepLink(IntentExtras.chatUri(chatId)))
        }
    }

    @Test
    fun parsesSettingsDeepLink() {
        assertEquals(DeepLink.Settings, parseDeepLink("openwebui-android://settings"))
    }

    @Test
    fun rejectsInvalidDeepLinks() {
        assertNull(parseDeepLink(null))
        assertNull(parseDeepLink(""))
        assertNull(parseDeepLink("https://chat.example.com/c/abc"))
        assertNull(parseDeepLink("openwebui-android://chat"))
        assertNull(parseDeepLink("openwebui-android://chat/"))
        assertNull(parseDeepLink("openwebui-android://unknown/abc"))
        assertNull(parseDeepLink("openwebui-android://settings/extra"))
    }
}
