package cn.ogay.wta.feature.bag

import cn.ogay.wta.core.data.PresetRules
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Exercise the measured plate bounds independently of Android's ScrollView. */
class PresetGridGeometryTest {
    /** The viewport ends exactly at plate six; the final four occupy two full rows below it. */
    @Test
    fun fullGridShowsThreeOfFiveRows() {
        val grid = PresetGridGeometry(gap = 6, maxSide = 56)
        grid.measure(width = 150, count = PresetRules.LIMIT)
        assertEquals(56, grid.side)
        assertEquals(16, grid.left(0, rtl = false))
        assertEquals(78, grid.left(1, rtl = false))
        assertEquals(180, grid.viewportHeight)
        assertEquals(grid.viewportHeight, grid.top(5) + grid.side)
        assertEquals(grid.viewportHeight + 6, grid.top(6))
        assertEquals(304, grid.contentHeight)
        assertEquals(grid.contentHeight, grid.top(9) + grid.side)
    }

    /** Five existing plates fit; creating preset six introduces a scrollable save slot. */
    @Test
    fun scrollRangeFollowsDynamicSlotsNotRecycledViews() {
        val grid = PresetGridGeometry(gap = 4, maxSide = 56)
        for (saved in 0..PresetRules.LIMIT) {
            val count = PresetRules.slotCount(saved)
            grid.measure(width = 104, count = count)
            assertEquals(158, grid.viewportHeight)
            assertEquals(grid.contentHeight, grid.top(count - 1) + grid.side)
            assertEquals(saved >= 6, grid.contentHeight > grid.viewportHeight)
            assertEquals(54 * ((count + 1) / 2 - 3), grid.contentHeight - grid.viewportHeight)
        }
    }

    /** No clipping on odd panel widths, including a narrow split screen or a wide tablet. */
    @Test
    fun eachRowFitsAndMirrorsWithoutChangingItsSlotOrder() {
        val grid = PresetGridGeometry(gap = 5, maxSide = 64)
        for (width in listOf(55, 93, 117, 153, 308)) {
            grid.measure(width, count = 10)
            assertTrue(grid.side in 1..64)
            for (slot in 0..9) {
                val x = grid.left(slot, rtl = false)
                assertTrue(x >= 0 && x + grid.side <= width)
                assertEquals(width - x - grid.side, grid.left(slot, rtl = true))
                assertEquals(slot / 2 * (grid.side + 5), grid.top(slot))
            }
        }
    }
}
