package com.openwebui.android.data

/**
 * Stored app settings (D9, D2, R15). No model is ever stored here (R10).
 * [nativeFeaturesAvailable] mirrors the last server compatibility check: false disables native
 * notifications and sharing while the Web UI chat still works.
 */
data class AppSettings(
    val serverUrl: String? = null,
    val notificationsEnabled: Boolean = true,
    val nativeFeaturesAvailable: Boolean = true,
)

interface SettingsStore {
    suspend fun current(): AppSettings
    suspend fun setServerUrl(url: String?)

    suspend fun setNotificationsEnabled(enabled: Boolean)

    /** Stores the server compatibility result from setup/settings checks (D2). */
    suspend fun setNativeFeaturesAvailable(available: Boolean) {}

    /** Sign-out cleanup: clears user preferences; keeps the server address and its compatibility. */
    suspend fun clearExceptServer()
}
