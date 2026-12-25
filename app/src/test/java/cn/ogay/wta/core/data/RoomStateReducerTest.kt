package cn.ogay.wta.core.data

import cn.ogay.wta.core.model.RoomConnectionState
import cn.ogay.wta.core.model.RoomMember
import cn.ogay.wta.core.model.RoomSnapshot
import cn.ogay.wta.core.model.RoomSyncPhase
import cn.ogay.wta.core.model.RoomSyncState
import cn.ogay.wta.core.model.RoomUiState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RoomStateReducerTest {
    private val base = RoomUiState(
        roomNo = "12345",
        selfUid = 1,
        ownerUid = 1,
        connection = RoomConnectionState.Connected,
        members = listOf(
            RoomMember(uid = 1, nickname = "我", roleId = 10, accessoryId = 100, isOwner = true),
            RoomMember(uid = 2, nickname = "乙", roleId = 20, accessoryId = 200, online = false),
        ),
    )

    @Test
    fun snapshotUsesOwnerFlagAndOnlineState() {
        val updated = RoomStateReducer.snapshot(
            base.copy(connection = RoomConnectionState.Connecting),
            RoomSnapshot(
                roomNo = "12345",
                isPublic = true,
                members = listOf(
                    RoomMember(uid = 2, nickname = "乙", isOwner = true, online = false),
                    RoomMember(uid = 3, nickname = "丙", online = true),
                ),
            ),
        )

        assertEquals(true, updated.isPublic)
        assertEquals(2, updated.ownerUid)
        assertTrue(updated.members.first { it.uid == 2 }.isOwner)
        assertFalse(updated.members.first { it.uid == 3 }.isOwner)
        assertEquals(RoomConnectionState.Connected, updated.connection)
    }

    /** An authoritative roster must not revive a cached owner after reconnect. */
    @Test
    fun ownerMissingFromNewRosterCannotChangePublicState() {
        val snapshot = RoomSnapshot("12345", false, listOf(RoomMember(1), RoomMember(2)))
        val state = RoomStateReducer.snapshot(base, snapshot).copy(sync = RoomSyncState(roster = RoomSyncPhase.Ready))
        assertFalse(state.canSetPublic)
        assertFalse(state.members.any { it.isOwner })
        assertEquals(0, state.ownerUid)
        assertEquals(10, state.members.first().roleId)
    }

    @Test
    fun desktopPatchesKeepOfflineAndOwnerWhileUpdatingAppearance() {
        val updated = RoomStateReducer.event(
            base,
            RoomProtocolEvent.MemberStates(
                listOf(
                    RoomMemberPatch(uid = 2, nickname = "乙2", roleId = 21, accessoryId = 201),
                ),
            ),
        )

        val member = updated.members.first { it.uid == 2 }
        assertEquals(21, member.roleId)
        assertEquals(201, member.accessoryId)
        assertEquals("乙2", member.nickname)
        assertFalse(member.online)
        assertEquals(1, updated.ownerUid)
        assertTrue(updated.members.first { it.uid == 1 }.isOwner)
    }

    @Test
    fun snapshotKeepsAppearanceDeliveredBeforeMembership() {
        val withAppearance = base.copy(
            members = listOf(RoomMember(uid = 2, nickname = "乙", roleId = 15011001, accessoryId = 101)),
        )
        val updated = RoomStateReducer.snapshot(
            withAppearance,
            RoomSnapshot(
                roomNo = "12345",
                isPublic = false,
                members = listOf(RoomMember(uid = 2, nickname = "乙2", online = true)),
            ),
        )
        val member = updated.members.single()
        assertEquals("乙2", member.nickname)
        assertEquals(15011001, member.roleId)
        assertEquals(101, member.accessoryId)
    }

    @Test
    fun joinedMemberIsUpsertedAndOwnerTransferNormalizesFlags() {
        val joined = RoomStateReducer.event(
            base,
            RoomProtocolEvent.MemberJoined(RoomMember(uid = 3, nickname = "丙", roleId = 30)),
        )
        assertEquals(3, joined.members.size)
        assertTrue(joined.members.first { it.uid == 3 }.online)

        val transferred = RoomStateReducer.event(
            joined,
            RoomProtocolEvent.OwnerChanged(3),
        )
        assertEquals(3, transferred.ownerUid)
        assertTrue(transferred.members.first { it.uid == 3 }.isOwner)
        assertFalse(transferred.members.first { it.uid == 1 }.isOwner)
    }

    @Test
    fun offlineLeaveAndKickChangeMembershipAndOwner() {
        val offline = RoomStateReducer.event(base, RoomProtocolEvent.MemberOffline(1))
        assertFalse(offline.members.first { it.uid == 1 }.online)

        val ownerLeft = RoomStateReducer.event(base, RoomProtocolEvent.MemberLeft(1))
        assertEquals(0, ownerLeft.ownerUid)
        assertEquals(listOf(2), ownerLeft.members.map { it.uid })
        assertFalse(ownerLeft.members.any { it.isOwner })

        val kicked = RoomStateReducer.event(base, RoomProtocolEvent.MembersKicked(listOf(1, 2)))
        assertTrue(kicked.members.isEmpty())
        assertEquals(0, kicked.ownerUid)
    }

    @Test
    fun roomClosedClearsMembershipButKeepsSelfUid() {
        val closed = RoomStateReducer.event(base, RoomProtocolEvent.RoomClosed)
        assertNull(closed.roomNo)
        assertTrue(closed.members.isEmpty())
        assertEquals(0, closed.ownerUid)
        assertEquals(1, closed.selfUid)
    }

    @Test
    fun tapHintsMarkMembersOnlineWithoutDroppingOthers() {
        val updated = RoomStateReducer.event(base, RoomProtocolEvent.MembersTapped(listOf(2)))
        assertTrue(updated.members.first { it.uid == 2 }.online)
        assertEquals(2, updated.members.size)
    }

    @Test
    fun updateWithoutKnownRoleOnlyMergesExistingMembers() {
        val existing = RoomStateReducer.event(
            base,
            RoomProtocolEvent.MemberUpdated(RoomMemberPatch(uid = 2, nickname = "改名")),
        )
        assertEquals("改名", existing.members.first { it.uid == 2 }.nickname)
        assertEquals(20, existing.members.first { it.uid == 2 }.roleId)

        val unknown = RoomStateReducer.event(
            base,
            RoomProtocolEvent.MemberUpdated(RoomMemberPatch(uid = 99, nickname = "未知")),
        )
        assertEquals(2, unknown.members.size)
    }
}
