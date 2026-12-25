package cn.ogay.wta.core.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import java.io.IOException

private val Context.sessionDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "wta_session",
)

/**
 * DataStore-backed session storage. A cold start only reads this file; it never
 * rotates or clears the token (unlike the original APK's prepareProcess).
 */
class DataStoreSessionStore internal constructor(private val dataStore: DataStore<Preferences>) : SessionStore {
    constructor(context: Context) : this(context.applicationContext.sessionDataStore)

    override suspend fun read(): StoredSession {
        val preferences = dataStore.data
            .catch { error ->
                if (error is IOException) emit(emptyPreferences()) else throw error
            }
            .first()
        return StoredSession(
            token = preferences[Keys.TOKEN],
            playerId = preferences[Keys.PLAYER_ID],
            nickname = preferences[Keys.NICKNAME],
            expireAtMs = preferences[Keys.EXPIRE_AT_MS],
            cachedToken = preferences[Keys.CACHED_TOKEN],
            cachedPlayerId = preferences[Keys.CACHED_PLAYER_ID],
            cachedNickname = preferences[Keys.CACHED_NICKNAME],
            cachedExpireAtMs = preferences[Keys.CACHED_EXPIRE_AT_MS],
            sessionVersion = preferences[Keys.SESSION_VERSION] ?: 0L,
            touchUid = preferences[Keys.TOUCH_UID],
            touchBackend = preferences[Keys.TOUCH_BACKEND],
        )
    }

    override suspend fun write(session: StoredSession) {
        dataStore.edit { preferences ->
            preferences.putNullable(Keys.TOKEN, session.token)
            preferences.putNullable(Keys.PLAYER_ID, session.playerId)
            preferences.putNullable(Keys.NICKNAME, session.nickname)
            preferences.putNullable(Keys.EXPIRE_AT_MS, session.expireAtMs)
            preferences.putNullable(Keys.CACHED_TOKEN, session.cachedToken)
            preferences.putNullable(Keys.CACHED_PLAYER_ID, session.cachedPlayerId)
            preferences.putNullable(Keys.CACHED_NICKNAME, session.cachedNickname)
            preferences.putNullable(Keys.CACHED_EXPIRE_AT_MS, session.cachedExpireAtMs)
            preferences[Keys.SESSION_VERSION] = session.sessionVersion
            preferences.putNullable(Keys.TOUCH_UID, session.touchUid)
            preferences.putNullable(Keys.TOUCH_BACKEND, session.touchBackend)
        }
    }

    private fun MutablePreferences.putNullable(key: Preferences.Key<String>, value: String?) {
        if (value == null) remove(key) else this[key] = value
    }

    private fun MutablePreferences.putNullable(key: Preferences.Key<Long>, value: Long?) {
        if (value == null) remove(key) else this[key] = value
    }

    private object Keys {
        val TOKEN = stringPreferencesKey("token")
        val PLAYER_ID = stringPreferencesKey("player_id")
        val NICKNAME = stringPreferencesKey("nickname")
        val EXPIRE_AT_MS = longPreferencesKey("expire_at_ms")
        val CACHED_TOKEN = stringPreferencesKey("cached_token")
        val CACHED_PLAYER_ID = stringPreferencesKey("cached_player_id")
        val CACHED_NICKNAME = stringPreferencesKey("cached_nickname")
        val CACHED_EXPIRE_AT_MS = longPreferencesKey("cached_expire_at_ms")
        val SESSION_VERSION = longPreferencesKey("session_version")
        val TOUCH_UID = longPreferencesKey("touch_uid")
        val TOUCH_BACKEND = stringPreferencesKey("touch_backend")
    }
}
