package com.openwebui.android.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Stores the renewable session encrypted with an Android Keystore AES-GCM key (D3, N1).
 * Corrupt or undecryptable data is discarded and treated as signed out. Tokens are never logged.
 */
class EncryptedTokenStore internal constructor(
    context: Context,
    private val keyProvider: () -> SecretKey,
) : TokenStore {
    constructor(context: Context) : this(context, AndroidKeyStoreKey::getOrCreate)

    private val preferences = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }
    private val lock = Any()

    override suspend fun load(): AuthTokens? = withContext(Dispatchers.IO) {
        synchronized(lock) {
            val stored = preferences.getString(KEY_TOKENS, null) ?: return@synchronized null
            try {
                val parts = stored.split('.')
                if (parts.size != 2) {
                    clearLocked()
                    return@synchronized null
                }
                val iv = Base64.decode(parts[0], Base64.NO_WRAP)
                val ciphertext = Base64.decode(parts[1], Base64.NO_WRAP)
                val cipher = Cipher.getInstance(TRANSFORMATION)
                cipher.init(Cipher.DECRYPT_MODE, keyProvider(), GCMParameterSpec(GCM_TAG_BITS, iv))
                val plaintext = cipher.doFinal(ciphertext)
                val dto = json.decodeFromString<TokenDto>(plaintext.toString(Charsets.UTF_8))
                AuthTokens(
                    accessToken = dto.accessToken,
                    refreshToken = dto.refreshToken,
                    sessionId = dto.sessionId,
                    accessExpiresAtMillis = dto.accessExpiresAtMillis,
                    refreshExpiresAtMillis = dto.refreshExpiresAtMillis,
                    pendingRefreshRequestId = dto.pendingRefreshRequestId,
                )
            } catch (_: Exception) {
                clearLocked()
                null
            }
        }
    }

    override suspend fun save(tokens: AuthTokens) {
        withContext(Dispatchers.IO) {
            synchronized(lock) {
                val plaintext = json.encodeToString(
                    TokenDto.serializer(),
                    TokenDto(
                        accessToken = tokens.accessToken,
                        refreshToken = tokens.refreshToken,
                        sessionId = tokens.sessionId,
                        accessExpiresAtMillis = tokens.accessExpiresAtMillis,
                        refreshExpiresAtMillis = tokens.refreshExpiresAtMillis,
                        pendingRefreshRequestId = tokens.pendingRefreshRequestId,
                    ),
                ).toByteArray(Charsets.UTF_8)
                val cipher = Cipher.getInstance(TRANSFORMATION)
                cipher.init(Cipher.ENCRYPT_MODE, keyProvider())
                val ciphertext = cipher.doFinal(plaintext)
                val encoded = Base64.encodeToString(cipher.iv, Base64.NO_WRAP) +
                    "." +
                    Base64.encodeToString(ciphertext, Base64.NO_WRAP)
                preferences.edit().putString(KEY_TOKENS, encoded).commit()
            }
        }
    }

    override suspend fun clear() {
        withContext(Dispatchers.IO) {
            synchronized(lock) { clearLocked() }
        }
    }

    private fun clearLocked() {
        preferences.edit().remove(KEY_TOKENS).commit()
    }

    @Serializable
    private data class TokenDto(
        val accessToken: String,
        val refreshToken: String,
        val sessionId: String,
        val accessExpiresAtMillis: Long,
        val refreshExpiresAtMillis: Long,
        val pendingRefreshRequestId: String? = null,
    )

    private object AndroidKeyStoreKey {
        fun getOrCreate(): SecretKey {
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            val existing = keyStore.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry
            if (existing != null) return existing.secretKey

            val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
            val spec = KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
            generator.init(spec)
            return generator.generateKey()
        }
    }

    private companion object {
        const val PREFS_NAME = "openwebui_tokens"
        const val KEY_TOKENS = "tokens"
        const val KEY_ALIAS = "openwebui_session_tokens"
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val GCM_TAG_BITS = 128
    }
}
