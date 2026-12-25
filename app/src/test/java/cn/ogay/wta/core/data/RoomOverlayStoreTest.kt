package cn.ogay.wta.core.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringSetPreferencesKey
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Use the production preference codec and layout flow without binding an Android window. */
class RoomOverlayStoreTest {
    private val data = object : DataStore<Preferences> {
        override val data = MutableStateFlow(emptyPreferences())

        /** Keep the latest transaction available to the next simulated process. */
        override suspend fun updateData(transform: suspend (Preferences) -> Preferences) =
            transform(data.value).also { data.value = it }
    }

    /** Keep old UID anchors in portrait; new landscape anchors neither seed nor replace another view. */
    @Test
    fun migratedPositionsRemainIndependentByUidAndOrientation() = runTest {
        data.edit { it[stringSetPreferencesKey("member_positions")] = setOf("42:0.25:0.5", "bad") }
        val store = RoomOverlayStore(data)
        val legacy = mapOf(42 to MemberPosition(.25f, .5f))
        val initial = store.layout.first().second
        assertEquals(legacy, initial.forOrientation(false))
        assertTrue(initial.forOrientation(true).isEmpty())
        val wide = MemberPosition(.75f, 0f)
        store.setMemberPosition(42, wide, landscape = true)
        store.setMemberPosition(43, MemberPosition(0f, 1f), landscape = false)
        store.setMemberPosition(42, MemberPosition(Float.NaN, 1f), landscape = true)
        store.setMemberVisible(42, visible = false)
        val (config, restored) = RoomOverlayStore(data).layout.first()
        assertEquals(legacy + (43 to MemberPosition(0f, 1f)), restored.forOrientation(false))
        assertEquals(mapOf(42 to wide), restored.forOrientation(true))
        assertFalse(config.isMemberPetVisible(42, selfUid = 1))
    }

    /** Leaving a room clears both orientations but must not change visibility preferences. */
    @Test
    fun leavingClearsBothSetsOfPositionsWithoutLosingVisibility() = runTest {
        val store = RoomOverlayStore(data)
        store.setOnlyShowSelf(true)
        store.setMemberVisible(42, visible = false)
        for (landscape in listOf(false, true)) {
            store.setMemberPosition(42, MemberPosition(.1f, .7f), landscape)
        }
        store.clearMemberPositions()
        val (config, restored) = RoomOverlayStore(data).layout.first()
        assertEquals(RoomOverlayConfig(onlyShowSelf = true, hiddenMemberUids = setOf(42)), config)
        assertTrue(restored.forOrientation(false).isEmpty())
        assertTrue(restored.forOrientation(true).isEmpty())
    }
}
