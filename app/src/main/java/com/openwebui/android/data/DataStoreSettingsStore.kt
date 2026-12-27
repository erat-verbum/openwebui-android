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

    override suspend fun setNativeFeaturesAvailable(available: Boolean) {
        dataStore.edit { preferences -> preferences[KEY_NATIVE_FEATURES_AVAILABLE] = available }
    }

    override suspend fun clearExceptServer() {
        dataStore.edit { preferences ->
            preferences.remove(KEY_NOTIFICATIONS_ENABLED)
        }
    }

    private companion object {
        val KEY_SERVER_URL = stringPreferencesKey("server_url")
        val KEY_NOTIFICATIONS_ENABLED = booleanPreferencesKey("notifications_enabled")
        val KEY_NATIVE_FEATURES_AVAILABLE = booleanPreferencesKey("native_features_available")
    }
}
