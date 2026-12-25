package cn.ogay.wta.app

import org.junit.Assert.assertEquals
import org.junit.Test

/** Exercise the navigation policy without a window or a frame clock. */
class TabTransitionTest {
    /** Skipping tabs must not increase travel; a mirrored rail reverses physical direction. */
    @Test
    fun allFiveTabsUseOneMirroredStep() {
        for (from in 0..4) for (to in 0..4) {
            val step = when {
                from == to -> 0f
                from < to -> 10f
                else -> -10f
            }
            assertEquals(step, tabEntryDp(from, to, rtl = false, enabled = true), 0f)
            assertEquals(-step, tabEntryDp(from, to, rtl = true, enabled = true), 0f)
        }
    }

    /** A cold or restored page, a notification target and disabled animations all settle immediately. */
    @Test
    fun onlyAnAnimatedUserSelectionMayMove() {
        for (rtl in listOf(false, true)) for (target in 0..4) {
            assertEquals(0f, tabEntryDp(null, target, rtl, enabled = true), 0f)
            for (previous in 0..4) {
                assertEquals(0f, tabEntryDp(previous, target, rtl, enabled = false), 0f)
            }
        }
    }
}
