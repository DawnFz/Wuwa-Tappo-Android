package cn.ogay.wta.core.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RoomOverlayConfigTest {
    @Test
    fun onlyShowSelfHidesEveryTeammateButKeepsSelf() {
        val config = RoomOverlayConfig(onlyShowSelf = true)
        assertFalse(config.isMemberPetVisible(uid = 20, selfUid = 10))
        assertFalse(config.isMemberPetVisible(uid = 10, selfUid = 10))
    }

    @Test
    fun singleMemberCanBeHiddenAndShownAgain() {
        val hidden = RoomOverlayConfig(hiddenMemberUids = setOf(20))
        assertFalse(hidden.isMemberPetVisible(uid = 20, selfUid = 10))
        assertTrue(hidden.isMemberPetVisible(uid = 21, selfUid = 10))

        val shown = hidden.copy(hiddenMemberUids = hidden.hiddenMemberUids - 20)
        assertTrue(shown.isMemberPetVisible(uid = 20, selfUid = 10))
    }

    @Test
    fun invalidOrSelfUidsAreNeverVisibleAsMemberPets() {
        val config = RoomOverlayConfig()
        assertFalse(config.isMemberPetVisible(uid = 0, selfUid = 10))
        assertFalse(config.isMemberPetVisible(uid = -1, selfUid = 10))
        assertFalse(config.isMemberPetVisible(uid = 10, selfUid = 10))
    }
}
