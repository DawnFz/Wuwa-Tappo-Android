package cn.ogay.wta.core.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import java.io.IOException

/**
 * Who may see other players' desktop pets. Mirrors the official clients:
 * "only show my own pet" hides every teammate in one switch, while individual
 * members can be hidden with their row's eye button when that switch is off.
 */
data class RoomOverlayConfig(
    val onlyShowSelf: Boolean = false,
    val hiddenMemberUids: Set<Int> = emptySet(),
) {
    fun isMemberPetVisible(uid: Int, selfUid: Int): Boolean =
        uid > 0 && uid != selfUid && !onlyShowSelf && uid !in hiddenMemberUids
}

/**
 * A member pet's window position relative to the usable overlay area. Fractions
 * keep the saved spot valid across rotation, window-size and density changes.
 */
data class MemberPosition(
    val xFraction: Float,
    val yFraction: Float,
)

/** Both orientation maps travel in the same snapshot as the room's visibility settings. */
internal data class MemberAnchors(
    val portrait: Map<Int, MemberPosition> = emptyMap(),
    val landscape: Map<Int, MemberPosition> = emptyMap(),
) {
    /** Unsaved members are packed automatically in each orientation, not copied from the other one. */
    fun forOrientation(wide: Boolean): Map<Int, MemberPosition> = if (wide) landscape else portrait

    /** Update the current screen immediately while the matching DataStore edit is in flight. */
    fun withPosition(uid: Int, position: MemberPosition, wide: Boolean): MemberAnchors {
        val updated = forOrientation(wide) + (uid to position)
        return if (wide) copy(landscape = updated) else copy(portrait = updated)
    }
}

private val Context.roomOverlayDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "wta_room_overlay",
)

/**
 * DataStore persistence for room member pet visibility and dragged positions.
 * Member positions are keyed by uid and live only for the current room: they
 * are intentionally cleared when the room is exited so the set cannot grow
 * across rooms.
 */
class RoomOverlayStore internal constructor(private val dataStore: DataStore<Preferences>) {
    constructor(context: Context) : this(context.applicationContext.roomOverlayDataStore)

    private val preferences: Flow<Preferences> = dataStore.data
        .catch { error ->
            if (error is IOException) emit(emptyPreferences()) else throw error
        }

    val config: Flow<RoomOverlayConfig> = preferences.map(::readConfig).distinctUntilChanged()

    /** Read anchors and hidden UIDs atomically so a hidden member cannot flash at a fallback position. */
    internal val layout = preferences.map {
        readConfig(it) to MemberAnchors(
            portrait = decodeMemberPositions(it[Keys.MEMBER_POSITIONS].orEmpty()),
            landscape = decodeMemberPositions(it[Keys.LANDSCAPE_POSITIONS].orEmpty()),
        )
    }.distinctUntilChanged()

    suspend fun setOnlyShowSelf(value: Boolean) = update { it.copy(onlyShowSelf = value) }

    suspend fun setMemberVisible(uid: Int, visible: Boolean) {
        if (uid <= 0) return
        update { current ->
            if (visible) {
                current.copy(hiddenMemberUids = current.hiddenMemberUids - uid)
            } else {
                current.copy(hiddenMemberUids = current.hiddenMemberUids + uid)
            }
        }
    }

    /** Never overwrite anchors for other members or the other orientation from a stale UI snapshot. */
    suspend fun setMemberPosition(uid: Int, position: MemberPosition, landscape: Boolean) {
        if (uid <= 0) return
        val sanitized = sanitizeMemberPosition(position) ?: return
        dataStore.edit { preferences ->
            val key = if (landscape) Keys.LANDSCAPE_POSITIONS else Keys.MEMBER_POSITIONS
            val positions = decodeMemberPositions(preferences[key].orEmpty()) + (uid to sanitized)
            preferences[key] = positions.mapNotNullTo(mutableSetOf()) { (id, anchor) -> encodeMemberPosition(id, anchor) }
        }
    }

    /** Clears every other player's saved spot after the current room is left. */
    suspend fun clearMemberPositions() {
        dataStore.edit { preferences ->
            preferences.remove(Keys.MEMBER_POSITIONS)
            preferences.remove(Keys.LANDSCAPE_POSITIONS)
        }
    }

    private suspend fun update(transform: (RoomOverlayConfig) -> RoomOverlayConfig) {
        dataStore.edit { preferences ->
            writeConfig(preferences, transform(readConfig(preferences)))
        }
    }

    private fun readConfig(preferences: Preferences): RoomOverlayConfig = RoomOverlayConfig(
        onlyShowSelf = preferences[Keys.ONLY_SHOW_SELF] ?: false,
        hiddenMemberUids = preferences[Keys.HIDDEN_MEMBER_UIDS].orEmpty()
            .mapNotNull { it.toIntOrNull() }
            .filter { it > 0 }
            .toSet(),
    )

    private fun writeConfig(preferences: MutablePreferences, config: RoomOverlayConfig) {
        preferences[Keys.ONLY_SHOW_SELF] = config.onlyShowSelf
        preferences[Keys.HIDDEN_MEMBER_UIDS] = config.hiddenMemberUids
            .filter { it > 0 }
            .map(Int::toString)
            .toSet()
    }

    private object Keys {
        val ONLY_SHOW_SELF = booleanPreferencesKey("only_show_self")
        val HIDDEN_MEMBER_UIDS = stringSetPreferencesKey("hidden_member_uids")
        val MEMBER_POSITIONS = stringSetPreferencesKey("member_positions")
        val LANDSCAPE_POSITIONS = stringSetPreferencesKey("landscape_member_positions")
    }
}

internal fun encodeMemberPosition(uid: Int, position: MemberPosition): String? {
    if (uid <= 0) return null
    val sanitized = sanitizeMemberPosition(position) ?: return null
    return "$uid:${sanitized.xFraction}:${sanitized.yFraction}"
}

internal fun decodeMemberPositions(raw: Set<String>): Map<Int, MemberPosition> = buildMap {
    raw.forEach { entry ->
        val parts = entry.split(':', limit = 3)
        if (parts.size != 3) return@forEach
        val uid = parts[0].toIntOrNull()?.takeIf { it > 0 } ?: return@forEach
        val x = parts[1].toFloatOrNull() ?: return@forEach
        val y = parts[2].toFloatOrNull() ?: return@forEach
        val position = sanitizeMemberPosition(MemberPosition(x, y)) ?: return@forEach
        put(uid, position)
    }
}

private fun sanitizeMemberPosition(position: MemberPosition): MemberPosition? {
    if (!position.xFraction.isFinite() || !position.yFraction.isFinite()) return null
    return MemberPosition(
        xFraction = position.xFraction.coerceIn(0f, 1f),
        yFraction = position.yFraction.coerceIn(0f, 1f),
    )
}
