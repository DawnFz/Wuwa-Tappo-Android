package cn.ogay.wta.core.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import cn.ogay.wta.core.model.RoomConnectionState
import cn.ogay.wta.core.model.RoomMember
import cn.ogay.wta.core.model.RoomSyncPhase
import cn.ogay.wta.core.model.RoomSyncState
import cn.ogay.wta.core.model.RoomUiState
import cn.ogay.wta.core.model.UserProfile
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The history is local, opt-in and populated by confirmed rooms only, never by attempted joins. */
class RoomHistoryStoreTest {
    private val memory = object : DataStore<Preferences> {
        override val data = MutableStateFlow(emptyPreferences())
        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
            transform(data.value).also { data.value = it }
    }
    private val store = RoomHistoryStore(memory)

    /** Receiving a roster on the wrong connection or account cannot record a visit. */
    @Test
    fun requiresMatchingProfileAndConfirmedRoster() {
        val user = UserProfile(id = 7, roomNo = "00123")
        val state = RoomUiState(
            roomNo = "00123", selfUid = 7, members = listOf(RoomMember(7)),
            connection = RoomConnectionState.Connected, sync = RoomSyncState(roster = RoomSyncPhase.Ready),
        )
        assertEquals(7L to "00123", confirmedRoom(user, state))
        assertNull(confirmedRoom(user, state.copy(roomNo = "123")))
        assertNull(confirmedRoom(user, state.copy(selfUid = 6)))
        assertNull(confirmedRoom(user, state.copy(members = emptyList())))
        assertNull(confirmedRoom(user, state.copy(sync = RoomSyncState())))
        assertNull(confirmedRoom(user, state.copy(connection = RoomConnectionState.Reconnecting)))
        assertNull(confirmedRoom(null, state))
    }

    /** Disabled means no recording, not just a hidden list. Accounts cannot clear each other's data. */
    @Test
    fun optInReopenAndClearAreAccountScoped() = runTest {
        store.record(1, "00123")
        assertTrue(memory.data.value.asMap().isEmpty())
        assertFalse(store.enabled(0, true))
        assertTrue(store.enabled(1, true))
        store.record(1, "00123")
        store.record(1, "A-42")
        store.record(1, "00123")
        store.record(1, "bad room")
        store.record(1, "1\n2")
        store.record(1, "1".repeat(21))
        val reopened = RoomHistoryStore(memory)
        assertEquals(listOf("00123", "A-42"), reopened.observe(1).first().numbers)
        assertEquals(RoomHistory(), reopened.observe(2).first())
        reopened.enabled(2, true)
        reopened.record(2, "77")
        reopened.enabled(1, false)
        reopened.record(1, "88")
        assertEquals(listOf("00123", "A-42"), reopened.observe(1).first().numbers)
        reopened.clear(1)
        assertEquals(RoomHistory(), reopened.observe(1).first())
        assertEquals(listOf("77"), reopened.observe(2).first().numbers)
    }

    /** Bounded recency cannot evict a pin, resurrect a removed row or duplicate a visit. */
    @Test
    fun pinsSurvivePruningAndStaleRowsAreRejected() = runTest {
        store.enabled(7, true)
        for (n in 1..3) {
            store.record(7, n.toString())
            assertTrue(store.pin(7, n.toString(), true))
        }
        for (n in 4..24) store.record(7, n.toString())
        val history = store.observe(7).first()
        assertEquals(10, history.numbers.size)
        assertEquals(listOf("3", "2", "1", "24"), history.numbers.take(4))
        assertFalse(store.pin(7, "24", true))
        assertTrue(store.pin(7, "3", false))
        assertTrue(store.pin(7, "24", true))
        assertFalse(store.pin(7, "6", true))
        store.clear(7)
        assertTrue(store.observe(7).first().enabled)
        assertTrue(store.observe(7).first().pinned.isEmpty())
        assertFalse(store.pin(7, "1", true))
    }
}
