package cn.ogay.wta.core.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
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

    suspend fun setHideTaskCard(enabled: Boolean) {
        dataStore.edit { preferences ->
            preferences[Keys.HIDE_TASK_CARD] = enabled
        }
    }

    private object Keys {
        val HIDE_TASK_CARD = booleanPreferencesKey("hide_task_card")
    }
}
