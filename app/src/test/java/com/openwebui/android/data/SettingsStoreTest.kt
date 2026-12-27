package com.openwebui.android.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class SettingsStoreTest {
    @Test
    fun storesNormalizedServerAndClearsOnlyPreferencesExceptServer() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = DataStoreSettingsStore(context)

        val initial = store.current()
        assertNull(initial.serverUrl)
        assertTrue(initial.notificationsEnabled)
        assertTrue(initial.nativeFeaturesAvailable)

        store.setServerUrl("https://chat.example.com/")
        store.setNotificationsEnabled(false)
        store.setNativeFeaturesAvailable(false)

        val saved = store.current()
        assertEquals("https://chat.example.com", saved.serverUrl)
        assertFalse(saved.notificationsEnabled)
        assertFalse(saved.nativeFeaturesAvailable)

        store.clearExceptServer()

        val cleared = store.current()
        assertEquals("https://chat.example.com", cleared.serverUrl)
        assertTrue(cleared.notificationsEnabled)
        assertFalse(cleared.nativeFeaturesAvailable)

        store.setNativeFeaturesAvailable(true)
        assertTrue(store.current().nativeFeaturesAvailable)

        store.setServerUrl("chat.example.com/openwebui/?ignored=1#fragment")
        assertEquals("https://chat.example.com/openwebui", store.current().serverUrl)

        store.setServerUrl(null)
        assertNull(store.current().serverUrl)
    }
}
