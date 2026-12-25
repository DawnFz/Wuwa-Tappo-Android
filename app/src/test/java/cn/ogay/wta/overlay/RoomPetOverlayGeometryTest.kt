package cn.ogay.wta.overlay

import cn.ogay.wta.core.data.MemberAnchors
import cn.ogay.wta.core.data.MemberPosition
import cn.ogay.wta.core.model.PetOverlayConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RoomPetOverlayGeometryTest {
    private val area = PetOverlayGeometry.PixelArea(left = 10, top = 40, right = 1070, bottom = 2138)

    @Test
    fun memberSizeUsesOriginalPetWindowDimensions() {
        val size = RoomPetOverlayGeometry.memberSize(PetOverlayConfig(), 2f)

        assertEquals(240, size.width)
        assertEquals(256, size.height)
    }

    /** A settings change must resize other pets, even when the self window is off. */
    @Test
    fun membersFollowTheSameSliderWithoutMovingSavedAnchors() {
        val layout = MemberLayoutCache()
        val saved = mapOf(1 to MemberPosition(1f, 1f))
        for (scale in listOf(100, 150, 80, 117, 60)) {
            val config = PetOverlayConfig(sizePercent = scale)
            val member = RoomPetOverlayGeometry.memberSize(config, 2f)
            assertEquals("$scale%", PetOverlayGeometry.petSize(config, 2f).height, member.height)
            assertEquals("$scale%", PetOverlayGeometry.dp(120f * scale / 100f, 2f), member.width)
            val points = layout.positions(setOf(1, 2), area, member, 2f, null, saved, emptyMap())
            assertEquals(area.right - member.width, points.getValue(1).x)
            assertEquals(area.bottom - member.height, points.getValue(1).y)
            assertEquals(area.right - 2 * member.width - 8, points.getValue(2).x)
        }
    }

    /** The cached roster stays the same across rotation, but each anchor map must be applied in turn. */
    @Test
    fun cachedLayoutRestoresEachOrientationWithoutMovingAutomaticNeighbours() {
        val cache = MemberLayoutCache()
        val anchors = MemberAnchors(portrait = mapOf(1 to MemberPosition(0f, 1f)))
            .withPosition(1, MemberPosition(1f, 0f), wide = true)
        val wide = PetOverlayGeometry.PixelArea(25, 25, 2375, 1013)
        val size = PetOverlayGeometry.memberSize(100, 2f)
        val order = setOf(1, 2)
        for (screen in listOf(area, wide, area)) {
            val positions = cache.positions(
                order, screen, size, 2f, null, anchors.forOrientation(screen.landscape), emptyMap(),
            )
            val expected = if (screen.landscape) PetOverlayGeometry.PixelPoint(2135, 25)
            else PetOverlayGeometry.PixelPoint(10, 1882)
            assertEquals(expected, positions[1])
            assertEquals(screen.right - size.width, positions.getValue(2).x)
            assertEquals(screen.bottom - size.height, positions.getValue(2).y)
        }
    }

    /** A live drag against the old edge must not strand an enlarged window off screen. */
    @Test
    fun largerMemberClampsDraggedAnchorBeforePackingNeighbours() {
        val larger = PetOverlayGeometry.memberSize(150, 2f)
        val old = PetOverlayGeometry.PixelPoint(830, 1882)
        val points = RoomPetOverlayGeometry.positions(
            setOf(1, 2), area, larger, 2f, null, emptyMap(), mapOf(2 to old),
        )
        assertEquals(PetOverlayGeometry.PixelPoint(710, 1755), points[2])
        assertEquals(342, points.getValue(1).x)
    }

    /** Use the attached self window rather than assuming it shares a member’s scale. */
    @Test
    fun firstMemberSitsLeftOfActualSelfAtAllScales() {
        val member = PetOverlayGeometry.memberSize(100, 2f)
        for (scale in listOf(60, 80, 100, 150)) {
            val size = PetOverlayGeometry.petSize(PetOverlayConfig(sizePercent = scale), 2f)
            val self = area.copy(left = area.right - size.width, top = area.bottom - size.height)
            val first = RoomPetOverlayGeometry.layout(1, area, member.width, member.height, 2f, listOf(self)).single()
            assertEquals(self.left - 8 - member.width, first.x)
            assertEquals(1882, first.y)
        }
    }

    /** Members to the left of the pet wrap upward and never collide with earlier rows. */
    @Test
    fun fiveMembersFillLeftSlotsThenWrapUpWithoutOverlap() {
        val size = PetOverlayGeometry.memberSize(100, 2f)
        val self = area.copy(left = 772, top = 1882)
        val positions = RoomPetOverlayGeometry.layout(5, area, size.width, size.height, 2f, listOf(self))
        assertEquals(5, positions.size)
        assertEquals(524, positions.first().x)
        assertTrue(positions[3].y < positions[0].y)
        assertEquals(positions[3].y, positions[4].y)
        val occupied = mutableListOf(self)
        for (position in positions) {
            val right = position.x + size.width
            val bottom = position.y + size.height
            assertTrue(position.x >= area.left && right <= area.right)
            assertTrue(position.y >= area.top && bottom <= area.bottom)
            assertTrue(occupied.none { it.left < right && it.right > position.x && it.top < bottom && it.bottom > position.y })
            occupied += PetOverlayGeometry.PixelArea(position.x, position.y, right, bottom)
        }
    }

    /** Late saved UIDs reserve their spots before the first automatic row, even after rotation. */
    @Test
    fun savedAndDraggedMembersAreAnchorsButHiddenUidsAreNot() {
        val saved = mapOf(2 to MemberPosition(1f, 1f), 8 to MemberPosition(0f, 0f))
        for (screen in listOf(area, area.copy(right = 2138, bottom = 1070))) {
            val size = PetOverlayGeometry.memberSize(100, 1f)
            val bottom = screen.bottom - size.height
            val drag = PetOverlayGeometry.PixelPoint(screen.right - 244, bottom)
            val self = screen.copy(left = screen.right - 398, top = bottom, right = screen.right - 248)
            val positions = RoomPetOverlayGeometry.positions(
                setOf(1, 2, 3), screen, size, 1f, self, saved, mapOf(3 to drag),
            )
            assertEquals(setOf(1, 2, 3), positions.keys)
            assertEquals(PetOverlayGeometry.PixelPoint(screen.right - 120, bottom), positions[2])
            assertEquals(drag, positions[3])
            assertEquals(PetOverlayGeometry.PixelPoint(self.left - 124, bottom), positions[1])
        }
    }

    /** Reserve padding only where it fits; edge contact is preferable to an overlap. */
    @Test
    fun narrowScreensUseTouchingRowsBeforeOverlapping() {
        val narrow = PetOverlayGeometry.PixelArea(0, 0, 120, 256)
        val points = RoomPetOverlayGeometry.layout(2, narrow, 120, 128, 1f)
        assertEquals(listOf(128, 0), points.map { it.y })
    }

    /** Explicit user overlaps are not repaired and never move a neighbour onto the same spot. */
    @Test
    fun twoSavedWindowsMayShareAnOrigin() {
        val saved = listOf(1, 3).associateWith { MemberPosition(1f, 1f) }
        val points = RoomPetOverlayGeometry.positions(
            setOf(1, 2, 3), area, PetOverlayGeometry.memberSize(100, 1f), 1f, null, saved, emptyMap(),
        )
        assertEquals(points.getValue(1), points.getValue(3))
        assertEquals(826, points.getValue(2).x)
    }

    /** With no self window attached the bottom-right corner belongs to the first member. */
    @Test
    fun noPhantomSlotWhenOnlyMembersAreVisible() {
        val points = RoomPetOverlayGeometry.layout(1, area, 120, 128, 1f)
        assertEquals(PetOverlayGeometry.PixelPoint(950, 2010), points.single())
    }

    /** Exhausting the grid must not clamp every subsequent row onto the same two origins. */
    @Test
    fun crowdedAreaSpreadsOverflowInsteadOfStackingWindows() {
        val small = PetOverlayGeometry.PixelArea(0, 0, 250, 260)
        val points = RoomPetOverlayGeometry.layout(7, small, 120, 128, 1f)
        assertEquals(7, points.distinct().size)
        assertTrue(points.all { it.x in 0..130 && it.y in 0..132 })
    }

    @Test
    fun zeroMembersAndTinyAreasDoNotProduceInvalidPositions() {
        assertTrue(RoomPetOverlayGeometry.layout(0, area, 100, 80, 2f).isEmpty())

        val tiny = PetOverlayGeometry.PixelArea(0, 0, 20, 20)
        val positions = RoomPetOverlayGeometry.layout(3, tiny, 240, 256, 2f)
        assertEquals(3, positions.size)
        positions.forEach {
            assertEquals(0, it.x)
            assertEquals(0, it.y)
        }
    }
}
