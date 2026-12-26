package cn.ogay.wta.core.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import java.io.IOException

private val Context.appSettingsDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "wta_app_settings",
)

/** DataStore persistence for app-wide preferences independent of the signed-in account. */
class AppSettingsStore internal constructor(private val dataStore: DataStore<Preferences>) {
    constructor(context: Context) : this(context.applicationContext.appSettingsDataStore)

    val hideTaskCard: Flow<Boolean> = dataStore.data
        .catch { error ->
            if (error is IOException) emit(emptyPreferences()) else throw error
        }
        .map { preferences -> preferences[Keys.HIDE_TASK_CARD] ?: false }
        .distinctUntilChanged()

    val autoOpenChest: Flow<Boolean> = dataStore.data
        .catch { error ->
            if (error is IOException) emit(emptyPreferences()) else throw error
        }
        .map { preferences -> preferences[Keys.AUTO_OPEN_CHEST] ?: false }
        .distinctUntilChanged()

    val lastUpdateCheckMs: Flow<Long> = dataStore.data
        .catch { error ->
            if (error is IOException) emit(emptyPreferences()) else throw error
        }
        .map { preferences -> preferences[Keys.UPDATE_LAST_CHECK_MS] ?: 0L }
        .distinctUntilChanged()

    val ignoredUpdateVersion: Flow<String> = dataStore.data
        .catch { error ->
            if (error is IOException) emit(emptyPreferences()) else throw error
        }
        .map { preferences -> preferences[Keys.UPDATE_IGNORED_VERSION].orEmpty() }
        .distinctUntilChanged()

    suspend fun setHideTaskCard(enabled: Boolean) {
        dataStore.edit { preferences ->
            preferences[Keys.HIDE_TASK_CARD] = enabled
        }
    }

    suspend fun setAutoOpenChest(enabled: Boolean) {
        dataStore.edit { preferences ->
            preferences[Keys.AUTO_OPEN_CHEST] = enabled
        }
    }

    suspend fun setLastUpdateCheckMs(epochMs: Long) {
        dataStore.edit { preferences ->
            preferences[Keys.UPDATE_LAST_CHECK_MS] = epochMs.coerceAtLeast(0L)
        }
    }

    suspend fun setIgnoredUpdateVersion(version: String) {
        dataStore.edit { preferences ->
            preferences[Keys.UPDATE_IGNORED_VERSION] = version.trim()
        }
    }

    private object Keys {
        val HIDE_TASK_CARD = booleanPreferencesKey("hide_task_card")
        val AUTO_OPEN_CHEST = booleanPreferencesKey("auto_open_chest")
        val UPDATE_LAST_CHECK_MS = longPreferencesKey("update_last_check_ms")
        val UPDATE_IGNORED_VERSION = stringPreferencesKey("update_ignored_version")
    }
}
