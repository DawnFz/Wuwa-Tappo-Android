package cn.ogay.wta.feature.bag

import cn.ogay.wta.core.model.AppearanceSlot
import cn.ogay.wta.core.model.Artwork
import cn.ogay.wta.core.model.PresetEntry
import cn.ogay.wta.core.model.UserProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Reference-space regression cases for the two mask sizes and the five interactive emotes. */
class PreviewGeometryTest {
    private val art = Artwork("https://cdn.example/role", offsetX = 10, offsetY = -5, myOffsetX = 3, myOffsetY = 4)

    /** The whole outfit moves together; the accessory also moves within the scaled 200-unit layer. */
    @Test
    fun characterOffsetsAreAppliedInTheRightCoordinateSpaces() {
        val character = AppearanceSlot(1, x = -10, y = 5, myX = 7, myY = -8)
        val outfit = PreviewGeometry.outfit(character, art)
        assertPositions(outfit, 37f, 72.5f, 25f, 78.5f, 240f)
        val preset = PresetEntry(
            presetId = 7,
            characterAssetId = 1,
            characterOffsetX = character.x,
            characterOffsetY = character.y,
            characterMyOffsetX = character.myX,
            characterMyOffsetY = character.myY,
            accessoryOffsetX = 99,
            accessoryMyOffsetY = 99,
        )
        assertPositions(PreviewGeometry.preset(preset, art), 15.5f, 0.5f, 11.1f, 2.7f, 88f)
    }

    /** Rebinding empty or all-zero rows restores the original layer rectangles. */
    @Test
    fun noOffsetsPreserveTheOriginalMaskGeometry() {
        assertPositions(PreviewGeometry.outfit(null, null), 30f, 80.5f, 30f, 80.5f, 240f)
        assertPositions(PreviewGeometry.preset(PresetEntry(1, 1), null), 8.5f, 8.5f, 8.5f, 8.5f, 88f)
    }

    /** Missing pairs use catalog data, without replacing a real zero axis of a nonzero pair. */
    @Test
    fun catalogFallbackIsIndependentForEachOffsetPair() {
        assertPositions(PreviewGeometry.outfit(AppearanceSlot(1), art), 33f, 84.5f, 45f, 78.5f, 240f)
        val preset = PresetEntry(1, 1, characterMyOffsetX = -1)
        assertPositions(PreviewGeometry.preset(preset, art), 7.5f, 8.5f, 11.9f, 6.3f, 88f)
        val character = AppearanceSlot(1, y = 10)
        assertPositions(PreviewGeometry.outfit(character, art), 33f, 84.5f, 33f, 96.5f, 240f)
    }

    /** Click and drag use asset identifiers after the same filtering as the bitmap loader. */
    @Test
    fun occupiedSlotsUseOnlyPositiveIdsAndStopAtFive() {
        val slots = slots(0, -1, 901, 4, 360, 78, 543, 999)
        assertEquals(listOf(901, 4, 360, 78, 543), slots.ids)
        assertNull(slots.dragFrom(-1))
        assertNull(slots.dragFrom(5))
        val drag = requireNotNull(slots.dragFrom(2))
        assertEquals(360, slots.source(drag))
        assertEquals(901, slots.swapTarget(drag, 0))
        assertEquals(543, slots.swapTarget(drag, 4))
        assertNull(slots.swapTarget(drag, 2))
        assertNull(slots.swapTarget(drag, 5))
    }

    /** Recycled holders, empty slots and duplicate identifiers cannot target another item by mistake. */
    @Test
    fun staleOrAmbiguousDragsCannotRemoveOrSwap() {
        val original = slots(12, 42)
        val drag = requireNotNull(original.dragFrom(0))
        assertNull(original.dragFrom(2))
        assertNull(original.swapTarget(drag, 2))
        val rebound = slots(12, 42)
        assertNull(rebound.source(drag))
        assertNull(rebound.swapTarget(drag, 1))
        val duplicates = slots(12, 12, 42)
        assertNull(duplicates.dragFrom(0))
        assertNull(duplicates.swapTarget(requireNotNull(duplicates.dragFrom(2)), 1))
    }

    /** Build realistic profile rows without any Android framework dependencies. */
    private fun slots(vararg ids: Int): PreviewSlots = PreviewSlots(
        UserProfile(id = 1, emote = ids.map { AppearanceSlot(it) }),
    )

    /** Allow a small tolerance for the fractional 0.44 preset scale. */
    private fun assertPositions(
        layers: PreviewGeometry.Layers,
        left: Float,
        top: Float,
        accessoryLeft: Float,
        accessoryTop: Float,
        size: Float,
    ) {
        assertEquals(left, layers.left, 0.001f)
        assertEquals(top, layers.top, 0.001f)
        assertEquals(accessoryLeft, layers.accessoryLeft, 0.001f)
        assertEquals(accessoryTop, layers.accessoryTop, 0.001f)
        assertEquals(size, layers.size, 0f)
    }
}
