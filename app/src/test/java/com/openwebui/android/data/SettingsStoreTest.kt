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
        assertNull(initial.explainPrompt)
        assertNull(initial.summarizePrompt)
        assertNull(initial.translateLanguage)
        assertFalse(initial.boldText)

        store.setServerUrl("https://chat.example.com/")
        store.setNotificationsEnabled(false)
        store.setNativeFeaturesAvailable(false)
        store.setSharePrompts("Explain simply:", "Summarize in 3 bullets:", "  German  ")
        store.setBoldTextEnabled(true)

        val saved = store.current()
        assertEquals("https://chat.example.com", saved.serverUrl)
        assertFalse(saved.notificationsEnabled)
        assertFalse(saved.nativeFeaturesAvailable)
        assertEquals("Explain simply:", saved.explainPrompt)
        assertEquals("Summarize in 3 bullets:", saved.summarizePrompt)
        assertEquals("German", saved.translateLanguage)
        assertTrue(saved.boldText)

        store.setSharePrompts(null, "  Keep summary  ", "  Japanese  ")
        val partial = store.current()
        assertNull(partial.explainPrompt)
        assertEquals("Keep summary", partial.summarizePrompt)
        assertEquals("Japanese", partial.translateLanguage)

        store.clearExceptServer()

        val cleared = store.current()
        assertEquals("https://chat.example.com", cleared.serverUrl)
        assertTrue(cleared.notificationsEnabled)
        assertFalse(cleared.nativeFeaturesAvailable)
        assertNull(cleared.explainPrompt)
        assertNull(cleared.summarizePrompt)
        assertNull(cleared.translateLanguage)
        assertFalse(cleared.boldText)

        store.setNativeFeaturesAvailable(true)
        assertTrue(store.current().nativeFeaturesAvailable)

        store.setServerUrl("chat.example.com/openwebui/?ignored=1#fragment")
        assertEquals("https://chat.example.com/openwebui", store.current().serverUrl)

        store.setServerUrl(null)
        assertNull(store.current().serverUrl)
    }
}
