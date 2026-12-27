package com.openwebui.android.data

import android.content.Context
import android.util.Base64
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class EncryptedTokenStoreTest {
    // Robolectric has no AndroidKeyStore provider; inject a plain AES key to exercise the
    // full encrypt/store/load/decrypt path. The default constructor uses AndroidKeyStore.
    private val testKey = SecretKeySpec(ByteArray(32) { (it + 1).toByte() }, "AES")

    private fun store(context: Context) = EncryptedTokenStore(context) { testKey }

    @Test
    fun savesAndLoadsEncryptedTokens() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = store(context)
        store.clear()
        assertNull(store.load())

        val tokens = AuthTokens(
            accessToken = "access-token",
            refreshToken = "refresh-token",
            sessionId = "session-id",
            accessExpiresAtMillis = 1_700_009_000_000L,
            refreshExpiresAtMillis = 1_700_777_600_000L,
            pendingRefreshRequestId = "request-123",
        )
        store.save(tokens)
        assertEquals(tokens, store.load())

        val raw = context.getSharedPreferences("openwebui_tokens", Context.MODE_PRIVATE)
            .getString("tokens", null)
        assertFalse(raw.isNullOrBlank())
        assertFalse(raw!!.contains("access-token"))
        assertFalse(raw.contains("refresh-token"))

        store.clear()
        assertNull(store.load())
    }

    @Test
    fun corruptStoredDataIsDiscarded() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = store(context)
        val prefs = context.getSharedPreferences("openwebui_tokens", Context.MODE_PRIVATE)
        prefs.edit().putString("tokens", "not-a-valid-ciphertext").commit()

        assertNull(store.load())
        assertFalse(prefs.contains("tokens"))
    }

    @Test
    fun tamperedCiphertextIsDiscarded() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = store(context)
        val prefs = context.getSharedPreferences("openwebui_tokens", Context.MODE_PRIVATE)
        val tokens = AuthTokens("a", "r", "s", 1L, 2L)
        store.save(tokens)
        val raw = prefs.getString("tokens", null)!!
        val tampered = raw.dropLast(4) + "AAAA"
        prefs.edit().putString("tokens", tampered).commit()

        assertNull(store.load())
        assertFalse(prefs.contains("tokens"))
    }

    @Test
    fun legacyJsonWithoutPendingRefreshRequestIdDecodes() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = store(context)
        val prefs = context.getSharedPreferences("openwebui_tokens", Context.MODE_PRIVATE)
        val legacyJson = """{"accessToken":"a","refreshToken":"r","sessionId":"s","accessExpiresAtMillis":1,"refreshExpiresAtMillis":2}"""
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, testKey)
        val ciphertext = cipher.doFinal(legacyJson.toByteArray(Charsets.UTF_8))
        val encoded = Base64.encodeToString(cipher.iv, Base64.NO_WRAP) +
            "." +
            Base64.encodeToString(ciphertext, Base64.NO_WRAP)
        prefs.edit().putString("tokens", encoded).commit()

        assertEquals(AuthTokens("a", "r", "s", 1L, 2L, pendingRefreshRequestId = null), store.load())
    }

    @Test
    fun wrongKeyDiscardsStoredTokens() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = context.getSharedPreferences("openwebui_tokens", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        store(context).save(AuthTokens("a", "r", "s", 1L, 2L, pendingRefreshRequestId = "req"))
        val wrongKey = SecretKeySpec(ByteArray(32) { (it + 9).toByte() }, "AES")
        val wrongStore = EncryptedTokenStore(context) { wrongKey }

        assertNull(wrongStore.load())
        assertFalse(prefs.contains("tokens"))
    }

    @Test
    fun malformedIvIsDiscarded() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = store(context)
        val prefs = context.getSharedPreferences("openwebui_tokens", Context.MODE_PRIVATE)
        listOf(".AAAA", "not-base64!!.AAAA", "a.b.c", "AAAA").forEach { stored ->
            prefs.edit().putString("tokens", stored).commit()
            assertNull("stored=$stored", store.load())
            assertFalse("stored=$stored", prefs.contains("tokens"))
        }

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, testKey)
        val validCiphertext = Base64.encodeToString(
            cipher.doFinal("""{"accessToken":"a","refreshToken":"r","sessionId":"s","accessExpiresAtMillis":1,"refreshExpiresAtMillis":2}""".toByteArray()),
            Base64.NO_WRAP,
        )
        val zeroLengthIv = "." + validCiphertext
        prefs.edit().putString("tokens", zeroLengthIv).commit()
        assertNull(store.load())
        assertFalse(prefs.contains("tokens"))
    }
}
