package cn.ogay.wta.core.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import cn.ogay.wta.core.model.RoomConnectionState
import cn.ogay.wta.core.model.RoomSyncPhase
import cn.ogay.wta.core.model.RoomUiState
import cn.ogay.wta.core.model.UserProfile
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import java.io.IOException

private val Context.roomHistory by preferencesDataStore(name = "wta_room_history")
private val safeNumber = Regex("[A-Za-z0-9_-]{1,20}")
private const val MAX_ROOMS = 10
private const val MAX_PINS = 3

/** Never store failed join attempts, handshakes or another account's room. */
internal fun confirmedRoom(profile: UserProfile?, state: RoomUiState): Pair<Long, String>? {
    val number = state.roomNo ?: return null
    if (profile == null || profile.id <= 0 || profile.id != state.selfUid.toLong() || profile.roomNo != number) return null
    if (state.connection != RoomConnectionState.Connected || state.sync.roster != RoomSyncPhase.Ready) return null
    if (state.members.none { it.uid == state.selfUid } || !safeNumber.matches(number)) return null
    return profile.id to number
}

/** Keep recency separate from presentation so unpinning restores the original order. */
internal data class RoomHistory(
    val enabled: Boolean = false,
    val recent: List<String> = emptyList(),
    val pinned: Set<String> = emptySet(),
) {
    val pinsFull: Boolean get() = pinned.size >= MAX_PINS
    val numbers: List<String> get() = recent.sortedByDescending { it in pinned }

    /** A new unpinned visit may only displace the oldest other unpinned entry. */
    fun visit(number: String): RoomHistory {
        if (!enabled || !safeNumber.matches(number)) return this
        val next = listOf(number) + (recent - number)
        return copy(recent = if (next.size <= MAX_ROOMS) next else next - next.last { it !in pinned })
    }
}

/** Separate, opt-in room numbers; no timestamps, profile details, socket traffic or credentials. */
internal class RoomHistoryStore(private val store: DataStore<Preferences>) {
    constructor(context: Context) : this(context.applicationContext.roomHistory)

    /** Never emit one account's list as an initial placeholder for another. */
    fun observe(account: Long): Flow<RoomHistory> {
        if (account <= 0) return flowOf(RoomHistory())
        return store.data.map { read(it, account) }.distinctUntilChanged().catch { error ->
            if (error !is IOException) throw error
            emit(RoomHistory())
        }
    }

    /** Turning off recording retains previous entries until the explicit clear action. */
    suspend fun enabled(account: Long, value: Boolean) = edit(account) { it.copy(enabled = value) }

    /** Recording checks opt-in inside the edit, not when an async event is queued. */
    suspend fun record(account: Long, number: String) = edit(account) { it.visit(number) }

    /** Forget pins and history in the same transaction, retaining the opt-in choice. */
    suspend fun clear(account: Long) = edit(account) { RoomHistory(enabled = it.enabled) }

    /** Reject stale row callbacks and bound pins independently of history length. */
    suspend fun pin(account: Long, number: String, pinned: Boolean) = edit(account) { state ->
        if (number !in state.recent || (number in state.pinned) == pinned) return@edit null
        if (pinned && state.pinsFull) return@edit null
        state.copy(pinned = if (pinned) state.pinned + number else state.pinned - number)
    }

    /** A line stores an optional star and one bounded number, preserving leading zeroes. */
    private fun read(prefs: Preferences, account: Long): RoomHistory {
        val rows = prefs[stringPreferencesKey("rooms_$account")].orEmpty().lineSequence()
            .filter { safeNumber.matches(it.removePrefix("*")) }.distinctBy { it.removePrefix("*") }.take(MAX_ROOMS).toList()
        val recent = rows.map { it.removePrefix("*") }
        val pinned = rows.filter { it.startsWith('*') }.take(MAX_PINS).mapTo(mutableSetOf()) { it.drop(1) }
        return RoomHistory(prefs[booleanPreferencesKey("record_$account")] == true, recent, pinned)
    }

    /** No shared fallback account. A local disk failure must never interrupt room synchronization. */
    private suspend fun edit(account: Long, change: (RoomHistory) -> RoomHistory?): Boolean {
        if (account <= 0) return false
        var accepted = false
        try {
            store.edit transaction@{ prefs ->
                val old = read(prefs, account)
                val next = change(old) ?: return@transaction
                accepted = true
                if (old == next) return@transaction
                val enabled = booleanPreferencesKey("record_$account")
                val rooms = stringPreferencesKey("rooms_$account")
                if (next.enabled) prefs[enabled] = true else prefs.remove(enabled)
                if (next.recent.isEmpty()) prefs.remove(rooms) else {
                    prefs[rooms] = next.recent.joinToString("\n") { if (it in next.pinned) "*$it" else it }
                }
            }
        } catch (_: IOException) {
            return false
        }
        return accepted
    }
}
