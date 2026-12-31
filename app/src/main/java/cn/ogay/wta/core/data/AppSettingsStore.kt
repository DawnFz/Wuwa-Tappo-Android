package cn.ogay.wta.core.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import cn.ogay.wta.core.model.PresetRotationConfig
import cn.ogay.wta.core.model.PresetRotationOrder
import cn.ogay.wta.core.model.PresetRotationUnit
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

    val presetRotation: Flow<PresetRotationConfig> = dataStore.data
        .catch { error ->
            if (error is IOException) emit(emptyPreferences()) else throw error
        }
        .map(::readPresetRotation)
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

    suspend fun updatePresetRotation(transform: (PresetRotationConfig) -> PresetRotationConfig) {
        dataStore.edit { preferences ->
            val next = transform(readPresetRotation(preferences)).sanitized()
            preferences[Keys.PRESET_ROTATION_ENABLED] = next.enabled
            preferences[Keys.PRESET_ROTATION_UNIT] = next.unit.name
            preferences[Keys.PRESET_ROTATION_MINUTES] = next.minutes
            preferences[Keys.PRESET_ROTATION_HOURS] = next.hours
            preferences[Keys.PRESET_ROTATION_ORDER] = next.order.name
            preferences[Keys.PRESET_ROTATION_NEXT_AT_MS] = next.nextRotateAtMs
            preferences[Keys.PRESET_ROTATION_LAST_ID] = next.lastPresetId
        }
    }

    private fun readPresetRotation(preferences: Preferences): PresetRotationConfig = PresetRotationConfig(
        enabled = preferences[Keys.PRESET_ROTATION_ENABLED] ?: false,
        unit = PresetRotationUnit.entries.firstOrNull { it.name == preferences[Keys.PRESET_ROTATION_UNIT] }
            ?: PresetRotationUnit.MINUTES,
        minutes = preferences[Keys.PRESET_ROTATION_MINUTES] ?: PresetRotationConfig.DEFAULT_MINUTES,
        hours = preferences[Keys.PRESET_ROTATION_HOURS] ?: PresetRotationConfig.DEFAULT_HOURS,
        order = PresetRotationOrder.entries.firstOrNull { it.name == preferences[Keys.PRESET_ROTATION_ORDER] }
            ?: PresetRotationOrder.SEQUENTIAL,
        nextRotateAtMs = preferences[Keys.PRESET_ROTATION_NEXT_AT_MS] ?: 0L,
        lastPresetId = preferences[Keys.PRESET_ROTATION_LAST_ID] ?: 0,
    ).sanitized()

    private object Keys {
        val HIDE_TASK_CARD = booleanPreferencesKey("hide_task_card")
        val AUTO_OPEN_CHEST = booleanPreferencesKey("auto_open_chest")
        val UPDATE_LAST_CHECK_MS = longPreferencesKey("update_last_check_ms")
        val UPDATE_IGNORED_VERSION = stringPreferencesKey("update_ignored_version")
        val PRESET_ROTATION_ENABLED = booleanPreferencesKey("preset_rotation_enabled")
        val PRESET_ROTATION_UNIT = stringPreferencesKey("preset_rotation_unit")
        val PRESET_ROTATION_MINUTES = intPreferencesKey("preset_rotation_minutes")
        val PRESET_ROTATION_HOURS = intPreferencesKey("preset_rotation_hours")
        val PRESET_ROTATION_ORDER = stringPreferencesKey("preset_rotation_order")
        val PRESET_ROTATION_NEXT_AT_MS = longPreferencesKey("preset_rotation_next_at_ms")
        val PRESET_ROTATION_LAST_ID = intPreferencesKey("preset_rotation_last_id")
    }
}
