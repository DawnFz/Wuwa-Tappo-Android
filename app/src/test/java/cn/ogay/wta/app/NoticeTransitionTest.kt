package cn.ogay.wta.app

import org.junit.Assert.assertEquals
import org.junit.Test

/** Pin interrupted notice transitions without emulating Android's frame clock. */
class NoticeTransitionTest {
    /** Replacing a visible notice should only extend its timeout, not flash it off and on. */
    @Test
    fun interruptionUsesOnlyTheRemainingDistance() {
        assertEquals(200L, noticeDurationMs(show = true, alpha = 0f, enabled = true))
        assertEquals(150L, noticeDurationMs(show = true, alpha = 0.25f, enabled = true))
        assertEquals(0L, noticeDurationMs(show = true, alpha = 1f, enabled = true))
        assertEquals(160L, noticeDurationMs(show = false, alpha = 1f, enabled = true))
        assertEquals(40L, noticeDurationMs(show = false, alpha = 0.25f, enabled = true))
        assertEquals(0L, noticeDurationMs(show = false, alpha = 0f, enabled = true))
    }

    /** Disabling system animations or detaching the view must snap either direction to its endpoint. */
    @Test
    fun disabledMotionNeverWaitsForAFrame() {
        for (show in listOf(false, true)) for (alpha in listOf(0f, 0.5f, 1f)) {
            assertEquals(0L, noticeDurationMs(show, alpha, enabled = false))
        }
    }
}
