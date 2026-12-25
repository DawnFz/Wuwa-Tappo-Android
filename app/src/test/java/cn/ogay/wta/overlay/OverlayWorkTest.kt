package cn.ogay.wta.overlay

import cn.ogay.wta.core.data.MemberPosition
import cn.ogay.wta.core.data.RoomOverlayConfig
import cn.ogay.wta.core.model.RoomConnectionState
import cn.ogay.wta.core.model.RoomMember
import cn.ogay.wta.core.model.RoomUiState
import cn.ogay.wta.overlay.PetOverlayGeometry.PixelArea
import cn.ogay.wta.overlay.PetOverlayGeometry.PixelPoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Work counters for the actual overlay decisions, independent of WindowManager and display speed. */
class OverlayWorkTest {
    private val area = PixelArea(8, 20, 420, 750)
    private val size = PetOverlayGeometry.memberSize(100, 1f)
    private val layout = MemberLayoutCache()

    /** A burst of roster patches with the same visible UID order only packs the grid once. */
    @Test
    fun unchangedPositionsReuseThePackedGrid() {
        val first = positions()
        repeat(32) { assertSame(first, positions()) }
        assertEquals(12, first.size)
        val reordered = positions(ids = (12 downTo 1).toList())
        assertEquals(first.getValue(1), reordered.getValue(12))
        assertNotSame(first, reordered)
        layout.clear()
        assertNotSame(reordered, positions(ids = (12 downTo 1).toList()))
        assertEquals(11, positions(ids = (2..12).toList()).size)
    }

    /** Every real geometry input can invalidate a previous result, including dragging over a saved anchor. */
    @Test
    fun layoutInvalidatesOnObstaclesDragRotationAndDensity() {
        val original = positions()
        val self = PixelArea(260, 600, 420, 750)
        val blocked = positions(self = self)
        assertTrue(blocked.getValue(1) != original.getValue(1))
        val saved = mapOf(1 to MemberPosition(0f, 0f))
        val anchored = positions(self = self, saved = saved)
        assertEquals(PixelPoint(8, 20), anchored[1])
        assertSame(anchored, positions(self = self, saved = saved.toMap()))
        val drag = mapOf(1 to PixelPoint(40, 42))
        val moved = positions(self = self, saved = saved, dragging = drag)
        assertEquals(drag[1], moved[1])
        assertEquals(anchored, positions(self = self, saved = saved))
        val rotated = PixelArea(20, 8, 750, 420)
        assertEquals(750 - size.width, positions(area = rotated).getValue(1).x)
        assertEquals(750 - 240, positions(area = rotated, density = 2f).getValue(1).x)
        assertEquals(original, positions())
    }

    /** Drive the service cache with newly created collections on every call. */
    private fun positions(
        ids: List<Int> = (1..12).toList(), area: PixelArea = this.area, density: Float = 1f,
        self: PixelArea? = null, saved: Map<Int, MemberPosition> = emptyMap(),
        dragging: Map<Int, PixelPoint> = emptyMap(),
    ) = layout.positions(ids.toSet(), area, PetOverlayGeometry.memberSize(100, density), density, self, saved, dragging)

    /** A notice or a loading flag cannot change a window, but exits and reconnects must still apply. */
    @Test
    fun roomUiOnlyChangesDoNotTriggerWindowSync() {
        val member = RoomMember(20, "A", roleId = 3)
        val state = RoomUiState(
            roomNo = "007", selfUid = 7, connection = RoomConnectionState.Connected, members = listOf(member),
        )
        assertTrue(state.samePetWindows(state.copy(loading = true, notice = "ok", rosterRevision = 9)))
        assertFalse(state.samePetWindows(state.copy(roomNo = null)))
        assertFalse(state.samePetWindows(state.copy(selfUid = 20)))
        assertFalse(state.samePetWindows(state.copy(connection = RoomConnectionState.Reconnecting)))
        for (other in listOf(member.copy(online = false), member.copy(nickname = "B"), member.copy(roleId = 9))) {
            assertFalse(state.samePetWindows(state.copy(members = listOf(other))))
        }
    }

    /** Hidden or disconnected members must not keep window resources after leaving the roster. */
    @Test
    fun retainedMembersAreFilteredInRosterOrder() {
        val state = RoomUiState(
            roomNo = "007", selfUid = 2, connection = RoomConnectionState.Connected,
            members = listOf(
                RoomMember(8, roleId = 3), RoomMember(2, roleId = 3), RoomMember(6, roleId = 0),
                RoomMember(4, roleId = 3, online = false), RoomMember(5, roleId = 1), RoomMember(3, roleId = 3),
            ),
        )
        val config = RoomOverlayConfig(hiddenMemberUids = setOf(5))
        assertEquals(listOf(8, 3), state.petMembers(config).keys.toList())
        assertEquals(listOf(8, 5, 3), state.petMembers(RoomOverlayConfig()).keys.toList())
        assertTrue(state.petMembers(config.copy(onlyShowSelf = true)).isEmpty())
        assertTrue(state.copy(connection = RoomConnectionState.Disconnected).petMembers(config).isEmpty())
        assertTrue(state.copy(roomNo = null).petMembers(config).isEmpty())
    }

    /** Dragging against the edge must not send the same layout to WindowManager on every event. */
    @Test
    fun dragOnlyReportsChangedClampedPixels() {
        val drag = PetDrag(100, 120, 50f, 60f)
        assertFalse(drag.move(50.1f, 60.2f, area, size.width, size.height))
        assertTrue(drag.move(51f, 61f, area, size.width, size.height))
        assertEquals(101, drag.x)
        assertEquals(121, drag.y)
        val changes = (0..63).count { drag.move(2000f + it, 3000f + it, area, size.width, size.height) }
        assertEquals(1, changes)
        assertEquals(area.right - size.width, drag.x)
        assertEquals(area.bottom - size.height, drag.y)
        assertTrue(drag.move(50f, 60f, area, size.width, size.height))
        assertEquals(100, drag.x)
        assertEquals(120, drag.y)
    }
}
