package com.openwebui.android.data

/**
 * Stored app settings (D9, D2, R15, R18). No model is ever stored here (R10).
 * [nativeFeaturesAvailable] mirrors the last server compatibility check: false disables native
 * notifications and sharing while the Web UI chat still works.
 * [explainPrompt]/[summarizePrompt] are optional custom share prompts; null means use the default.
 */
data class AppSettings(
    val serverUrl: String? = null,
    val notificationsEnabled: Boolean = true,
    val nativeFeaturesAvailable: Boolean = true,
    val explainPrompt: String? = null,
    val summarizePrompt: String? = null,
)

interface SettingsStore {
    suspend fun current(): AppSettings
    suspend fun setServerUrl(url: String?)

    suspend fun setNotificationsEnabled(enabled: Boolean)

    /** Stores the server compatibility result from setup/settings checks (D2). */
    suspend fun setNativeFeaturesAvailable(available: Boolean) {}

    /** Stores custom share-menu prompts; null clears a prompt back to its default (R18). */
    suspend fun setSharePrompts(explainPrompt: String?, summarizePrompt: String?) {}

    /** Sign-out cleanup: clears user preferences; keeps the server address and its compatibility. */
    suspend fun clearExceptServer()
}
