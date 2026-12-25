package cn.ogay.wta.core.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TabSwipeMathTest {
    @Test
    fun swipeTargetIndexHandlesLtrRtlAndBoundaries() {
        assertNull(swipeTargetIndex(current = 0, count = 5, dragDx = 120f, rtl = false))
        assertEquals(1, swipeTargetIndex(current = 0, count = 5, dragDx = -120f, rtl = false))
        assertEquals(1, swipeTargetIndex(current = 2, count = 5, dragDx = 120f, rtl = false))
        assertEquals(3, swipeTargetIndex(current = 2, count = 5, dragDx = -120f, rtl = false))
        assertNull(swipeTargetIndex(current = 4, count = 5, dragDx = -120f, rtl = false))

        assertEquals(1, swipeTargetIndex(current = 0, count = 5, dragDx = 120f, rtl = true))
        assertNull(swipeTargetIndex(current = 0, count = 5, dragDx = -120f, rtl = true))
        assertNull(swipeTargetIndex(current = 4, count = 5, dragDx = 120f, rtl = true))
        assertNull(swipeTargetIndex(current = 0, count = 1, dragDx = -120f, rtl = false))
        assertNull(swipeTargetIndex(current = 2, count = 5, dragDx = 0f, rtl = false))
    }

    @Test
    fun shouldCommitSwipeRespectsDistanceAndVelocity() {
        val width = 1000
        val minFling = 600f

        assertFalse(shouldCommitSwipe(dragDx = -299f, velocityX = 0f, widthPx = width, minFlingVelocityPx = minFling))
        assertTrue(shouldCommitSwipe(dragDx = -300f, velocityX = 0f, widthPx = width, minFlingVelocityPx = minFling))
        assertTrue(shouldCommitSwipe(dragDx = 320f, velocityX = 100f, widthPx = width, minFlingVelocityPx = minFling))

        assertTrue(shouldCommitSwipe(dragDx = -80f, velocityX = -900f, widthPx = width, minFlingVelocityPx = minFling))
        assertFalse(shouldCommitSwipe(dragDx = -20f, velocityX = -900f, widthPx = width, minFlingVelocityPx = minFling))
        assertFalse(shouldCommitSwipe(dragDx = -550f, velocityX = 800f, widthPx = width, minFlingVelocityPx = minFling))
        assertFalse(shouldCommitSwipe(dragDx = 0f, velocityX = -1000f, widthPx = width, minFlingVelocityPx = minFling))
    }

    @Test
    fun dampEdgeDragIsSymmetricAndBounded() {
        val width = 1000
        val right = dampEdgeDrag(500f, width)
        val left = dampEdgeDrag(-500f, width)
        assertEquals(0f, dampEdgeDrag(0f, width), 0f)
        assertEquals(-right, left, 0.0001f)
        assertTrue(right > 0f && right < width * 0.08f)
        assertTrue(dampEdgeDrag(100_000f, width) < width * 0.08f)
    }

    @Test
    fun progressAlphaAndTranslationsStayConsistent() {
        assertEquals(0f, swipeProgress(0f, 1000), 0f)
        assertEquals(0.5f, swipeProgress(-500f, 1000), 0.0001f)
        assertEquals(1f, swipeProgress(1500f, 1000), 0f)

        assertEquals(1f, swipeOutgoingAlpha(0f), 0.0001f)
        assertEquals(0.82f, swipeOutgoingAlpha(1f), 0.0001f)
        assertEquals(0.82f, swipeIncomingAlpha(0f), 0.0001f)
        assertEquals(1f, swipeIncomingAlpha(1f), 0.0001f)

        assertEquals(1000f, swipeIncomingTranslationX(0f, 1000, incomingFromRight = true), 0f)
        assertEquals(600f, swipeIncomingTranslationX(-400f, 1000, incomingFromRight = true), 0f)
        assertEquals(-1000f, swipeIncomingTranslationX(0f, 1000, incomingFromRight = false), 0f)
        assertEquals(-600f, swipeIncomingTranslationX(400f, 1000, incomingFromRight = false), 0f)

        assertEquals(-1f, tabSlideDirection(from = 0, to = 2, rtl = false), 0f)
        assertEquals(1f, tabSlideDirection(from = 3, to = 1, rtl = false), 0f)
        assertEquals(1f, tabSlideDirection(from = 0, to = 2, rtl = true), 0f)

        assertEquals(140L, settleDurationMs(0f))
        assertEquals(250L, settleDurationMs(1f))
        assertEquals(195L, settleDurationMs(0.5f))
    }
}
