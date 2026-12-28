package com.openwebui.android.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStoreFile
import com.openwebui.android.net.ServerUrl
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import java.io.IOException

class DataStoreSettingsStore(
    context: Context,
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) : SettingsStore {
    private val dataStore: DataStore<Preferences> = PreferenceDataStoreFactory.create(
        scope = scope,
        produceFile = { context.applicationContext.preferencesDataStoreFile("openwebui_settings") },
    )

    override suspend fun current(): AppSettings = dataStore.data
        .catch { error ->
            if (error is IOException) emit(emptyPreferences()) else throw error
        }
        .map { preferences ->
            AppSettings(
                serverUrl = preferences[KEY_SERVER_URL],
                notificationsEnabled = preferences[KEY_NOTIFICATIONS_ENABLED] ?: true,
                nativeFeaturesAvailable = preferences[KEY_NATIVE_FEATURES_AVAILABLE] ?: true,
                explainPrompt = preferences[KEY_EXPLAIN_PROMPT],
                summarizePrompt = preferences[KEY_SUMMARIZE_PROMPT],
                translateLanguage = preferences[KEY_TRANSLATE_LANGUAGE],
                boldText = preferences[KEY_BOLD_TEXT] ?: false,
            )
        }
        .first()

    override suspend fun setServerUrl(url: String?) {
        val normalized = ServerUrl.normalize(url)
        dataStore.edit { preferences ->
            if (normalized == null) preferences.remove(KEY_SERVER_URL) else preferences[KEY_SERVER_URL] = normalized
        }
    }

    override suspend fun setNotificationsEnabled(enabled: Boolean) {
        dataStore.edit { preferences -> preferences[KEY_NOTIFICATIONS_ENABLED] = enabled }
    }

    override suspend fun setBoldTextEnabled(enabled: Boolean) {
        dataStore.edit { preferences -> preferences[KEY_BOLD_TEXT] = enabled }
    }

    override suspend fun setNativeFeaturesAvailable(available: Boolean) {
        dataStore.edit { preferences -> preferences[KEY_NATIVE_FEATURES_AVAILABLE] = available }
    }

    override suspend fun setSharePrompts(
        explainPrompt: String?,
        summarizePrompt: String?,
        translateLanguage: String?,
    ) {
        val explain = explainPrompt?.trim()?.takeIf { it.isNotEmpty() }
        val summarize = summarizePrompt?.trim()?.takeIf { it.isNotEmpty() }
        val translate = translateLanguage?.trim()?.takeIf { it.isNotEmpty() }
        dataStore.edit { preferences ->
            if (explain == null) preferences.remove(KEY_EXPLAIN_PROMPT)
            else preferences[KEY_EXPLAIN_PROMPT] = explain
            if (summarize == null) preferences.remove(KEY_SUMMARIZE_PROMPT)
            else preferences[KEY_SUMMARIZE_PROMPT] = summarize
            if (translate == null) preferences.remove(KEY_TRANSLATE_LANGUAGE)
            else preferences[KEY_TRANSLATE_LANGUAGE] = translate
        }
    }

    override suspend fun clearExceptServer() {
        dataStore.edit { preferences ->
            preferences.remove(KEY_NOTIFICATIONS_ENABLED)
            preferences.remove(KEY_EXPLAIN_PROMPT)
            preferences.remove(KEY_SUMMARIZE_PROMPT)
            preferences.remove(KEY_TRANSLATE_LANGUAGE)
            preferences.remove(KEY_BOLD_TEXT)
        }
    }

    private companion object {
        val KEY_SERVER_URL = stringPreferencesKey("server_url")
        val KEY_NOTIFICATIONS_ENABLED = booleanPreferencesKey("notifications_enabled")
        val KEY_NATIVE_FEATURES_AVAILABLE = booleanPreferencesKey("native_features_available")
        val KEY_EXPLAIN_PROMPT = stringPreferencesKey("explain_prompt")
        val KEY_SUMMARIZE_PROMPT = stringPreferencesKey("summarize_prompt")
        val KEY_TRANSLATE_LANGUAGE = stringPreferencesKey("translate_language")
        val KEY_BOLD_TEXT = booleanPreferencesKey("bold_text")
    }
}
