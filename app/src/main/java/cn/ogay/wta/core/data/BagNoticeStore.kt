package cn.ogay.wta.core.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import cn.ogay.wta.core.model.BagAsset
import kotlinx.coroutines.flow.first
import java.io.IOException

private val Context.bagNotices by preferencesDataStore(name = "wta_bag_notices")

/** Per-account discoveries and switch reminders, independent of server favorites and session tokens. */
class BagNoticeStore(private val store: DataStore<Preferences>) {
    constructor(context: Context) : this(context.applicationContext.bagNotices)

    /** Only successful inventory snapshots reach here. An absent key is not an empty baseline. */
    suspend fun sync(accountId: Long, bags: List<BagAsset>): Set<Int> = editUnread(accountId) { prefs, unread ->
        val owned = bags.asSequence().filter { it.assetId > 0 && it.quantity > 0 }
            .map { it.assetId.toString() }.toSet()
        val key = stringSetPreferencesKey("known_$accountId")
        val known = prefs[key]
        prefs[key] = known.orEmpty() + owned
        if (known == null) emptySet() else (unread intersect owned) + (owned - known)
    }

    /** A null id is the explicit clear-all action, never a side effect of scrolling. */
    suspend fun markRead(accountId: Long, assetId: Int?): Set<Int> = editUnread(accountId) { _, unread ->
        if (assetId == null) emptySet() else unread - assetId.toString()
    }

    /** Read, transform and return the same committed unread set in one DataStore edit. */
    private suspend fun editUnread(
        accountId: Long,
        transform: (MutablePreferences, Set<String>) -> Set<String>,
    ): Set<Int> = withAccount(accountId, emptySet()) {
        val key = stringSetPreferencesKey("unread_$accountId")
        val updated = store.edit { prefs -> prefs[key] = transform(prefs, prefs[key].orEmpty()) }
        updated[key].orEmpty().mapNotNullTo(mutableSetOf(), String::toIntOrNull)
    }

    /** Missing or unreadable preferences always leave confirmation enabled. */
    suspend fun skipSwitchConfirmation(accountId: Long): Boolean = withAccount(accountId, false) {
        store.data.first()[switchKey(accountId)] == true
    }

    /** Save the opt-out only for the account that confirmed the switch. */
    suspend fun rememberSwitchChoice(accountId: Long) = withAccount(accountId, Unit) {
        store.edit { it[switchKey(accountId)] = true }
        Unit
    }

    /** Use no shared fallback key for missing identities. */
    private fun switchKey(accountId: Long) = booleanPreferencesKey("skip_switch_$accountId")

    /** Local I/O trouble should neither fail inventory loading nor swallow coroutine cancellation. */
    private suspend fun <T> withAccount(accountId: Long, fallback: T, block: suspend () -> T): T {
        if (accountId <= 0L) return fallback
        return try {
            block()
        } catch (_: IOException) {
            fallback
        }
    }
}
