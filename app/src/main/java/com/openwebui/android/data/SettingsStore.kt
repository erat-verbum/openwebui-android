package com.openwebui.android.data

/**
 * Stored app settings (D9, D2, R15, R18, R19). No model is ever stored here (R10).
 * [nativeFeaturesAvailable] mirrors the last server compatibility check: false disables native
 * notifications and sharing while the Web UI chat still works.
 * [explainPrompt]/[summarizePrompt] are optional custom share prompts; null means use the default.
 * [translateLanguage] is the Translate share target's language; null means use the default.
 * [boldText] renders all text in the Open WebUI page in bold for readability on e-readers.
 */
data class AppSettings(
    val serverUrl: String? = null,
    val notificationsEnabled: Boolean = true,
    val nativeFeaturesAvailable: Boolean = true,
    val explainPrompt: String? = null,
    val summarizePrompt: String? = null,
    val translateLanguage: String? = null,
    val boldText: Boolean = false,
)

interface SettingsStore {
    suspend fun current(): AppSettings
    suspend fun setServerUrl(url: String?)

    suspend fun setNotificationsEnabled(enabled: Boolean)

    /** Stores the Open WebUI bold-text display option (R21). */
    suspend fun setBoldTextEnabled(enabled: Boolean) {}

    /** Stores the server compatibility result from setup/settings checks (D2). */
    suspend fun setNativeFeaturesAvailable(available: Boolean) {}

    /** Stores share-menu prompts and translate language; null clears a value back to its default (R18, R19). */
    suspend fun setSharePrompts(
        explainPrompt: String?,
        summarizePrompt: String?,
        translateLanguage: String?,
    ) {}

    /** Sign-out cleanup: clears user preferences; keeps the server address and its compatibility. */
    suspend fun clearExceptServer()
}
