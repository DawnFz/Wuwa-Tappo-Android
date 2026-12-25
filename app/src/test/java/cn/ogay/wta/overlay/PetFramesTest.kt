package cn.ogay.wta.overlay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Exercise the same frame transitions used by the window, with stand-ins for decoded bitmaps. */
class PetFramesTest {
    private val normal = Any()
    private val blink = Any()
    private val resting = Any()
    private val left = Any()
    private val right = Any()
    private val heads = listOf(normal, blink)
    private val hands = listOf(resting, left, right)
    private val frames = TestFrames()

    /** Empty placeholders, full-image fallbacks and duplicate or missing alternates have no timer. */
    @Test
    fun staticWindowsScheduleNothingEvenWhenTapped() {
        frames.enable(true)
        for (layers in listOf(emptyList(), listOf(normal), listOf(normal, null), listOf(normal, normal))) {
            frames.bind(layers, listOf(resting, null, resting))
            repeat(20) { frames.tap() }
            assertTrue(frames.pending.isEmpty())
            assertEquals(0, frames.redraws)
        }
    }

    /** Rebinding compatible layers or requesting animation again must not queue a second blink. */
    @Test
    fun blinkRequiresBothAttachmentAndAnAlternateAndKeepsItsCadence() {
        frames.bind(heads, hands)
        assertTrue(frames.pending.isEmpty())
        frames.enable(true)
        frames.enable(true)
        frames.bind(heads, hands)
        assertSame(normal, frames.head)
        frames.runNext(4_800L)
        assertSame(blink, frames.head)
        frames.runNext(150L)
        assertSame(normal, frames.head)
        assertEquals(2, frames.redraws)
        assertEquals(listOf(4_800L), frames.pending.values.toList())
        assertEquals(3, frames.posts)
    }

    /** A late sprite load starts the clock, while reverting to a fallback cancels both transitions. */
    @Test
    fun replacingOrClearingLayersRetiresOutstandingWork() {
        frames.enable(true)
        frames.bind(heads, hands)
        frames.runNext(4_800L)
        frames.tap()
        assertEquals(2, frames.pending.size)
        frames.bind(emptyList(), emptyList())
        assertNull(frames.head)
        assertNull(frames.body)
        assertTrue(frames.pending.isEmpty())
        frames.bind(heads, hands)
        assertSame(normal, frames.head)
        assertSame(resting, frames.body)
        frames.runNext(4_800L)
        assertSame(blink, frames.head)
    }

    /** Only the latest tap deadline survives rapid alternation; release restores the normal frame. */
    @Test
    fun alternatingHandsUseOneReleaseTimerAndNoBlinkForSingleHead() {
        frames.bind(listOf(normal), hands)
        frames.enable(true)
        frames.tap()
        assertSame(left, frames.body)
        frames.tap()
        assertSame(right, frames.body)
        frames.runNext(160L)
        assertSame(resting, frames.body)
        assertTrue(frames.pending.isEmpty())
        assertEquals(3, frames.redraws)
    }

    /** An absent side falls back to rest without a redundant release; a shared hand only extends time. */
    @Test
    fun missingOrIdenticalHandsAvoidRedundantRedraws() {
        frames.enable(true)
        frames.bind(listOf(normal), listOf(resting, left, null))
        frames.tap()
        frames.tap()
        assertSame(resting, frames.body)
        assertTrue(frames.pending.isEmpty())
        assertEquals(2, frames.redraws)
        frames.bind(listOf(normal), listOf(resting, left, left))
        frames.tap()
        frames.tap()
        assertSame(left, frames.body)
        assertEquals(3, frames.redraws)
        frames.runNext(160L)
        assertEquals(4, frames.redraws)
    }

    /** Detachment restores open eyes and resting hands, including while both callbacks are pending. */
    @Test
    fun detachedWindowsCannotRestartAnimationOnRoomEvents() {
        frames.enable(true)
        frames.bind(heads, hands)
        frames.runNext(4_800L)
        frames.tap()
        frames.enable(false)
        val afterDetach = frames.redraws
        frames.enable(false)
        frames.tap()
        assertSame(normal, frames.head)
        assertSame(resting, frames.body)
        assertTrue(frames.pending.isEmpty())
        assertEquals(afterDetach, frames.redraws)
        frames.enable(true)
        frames.runNext(4_800L)
    }

    /** Measure only the text visible in this mode; identical truncation does not dirty the canvas. */
    @Test
    fun captionsOnlyRelayoutForVisibleSourceOrWidthChanges() {
        val widths = mutableListOf<Float>()
        val caption = PetCaption { source, width -> widths += width; source.take(3) }
        assertTrue(caption.update(false, "one", "1234"))
        repeat(100) { assertFalse(caption.update(false, "name-$it", "1234")) }
        assertFalse(caption.update(false, "two", "1235"))
        assertEquals("123", caption.shown)
        assertTrue(caption.update(true, "1235", "999"))
        assertTrue(caption.update(true, "six", "999"))
        repeat(100) { assertFalse(caption.update(true, "six", it.toString())) }
        assertEquals("six", caption.shown)
        assertEquals(listOf(100f, 100f, 156f, 156f), widths)
    }

    /** Touch feedback uses the real hand whenever possible and keeps exactly one reset deadline. */
    @Test
    fun selfPetUsesHandsBeforeThePressFallback() {
        frames.bind(listOf(normal), hands)
        frames.enable(true)
        frames.tap(pressFallback = true)
        assertSame(left, frames.body)
        assertFalse(frames.pressed)
        frames.tap(pressFallback = true)
        assertSame(right, frames.body)
        assertFalse(frames.pressed)
        frames.runNext(160L)
        assertSame(resting, frames.body)
        assertTrue(frames.pending.isEmpty())
    }

    /** Full images have no body layers. An explicit touch still has feedback, never an idle timer. */
    @Test
    fun fullImagePressSettlesOnceAndStopsOnDetach() {
        frames.bind(emptyList(), emptyList())
        frames.enable(true)
        assertTrue(frames.pending.isEmpty())
        repeat(3) { frames.tap(pressFallback = true) }
        assertTrue(frames.pressed)
        assertEquals(1, frames.redraws)
        frames.runNext(160L)
        assertFalse(frames.pressed)
        assertEquals(2, frames.redraws)
        frames.tap(pressFallback = true)
        frames.enable(false)
        frames.tap(pressFallback = true)
        assertFalse(frames.pressed)
        assertTrue(frames.pending.isEmpty())
    }

    /** A missing hand must not leave a character squashed after a sprite change. */
    @Test
    fun replacementClearsMissingHandFeedback() {
        frames.bind(listOf(normal), listOf(resting, left, null))
        frames.enable(true)
        frames.tap(pressFallback = true)
        assertSame(left, frames.body)
        frames.tap(pressFallback = true)
        assertSame(resting, frames.body)
        assertTrue(frames.pressed)
        frames.bind(listOf(normal), hands)
        assertFalse(frames.pressed)
        assertTrue(frames.pending.isEmpty())
    }

    /** Simulate a single main-thread callback queue, failing if a transition accidentally doubles up. */
    private class TestFrames : PetFrames<Any>() {
        val pending = mutableMapOf<Runnable, Long>()
        var posts = 0
        var redraws = 0

        override fun schedule(action: Runnable, delayMs: Long) {
            posts++
            assertNull(pending.put(action, delayMs))
        }

        override fun cancel(action: Runnable) {
            pending.remove(action)
        }

        override fun redraw() {
            redraws++
        }

        /** Consume precisely one expected deadline instead of waiting on an actual handler. */
        fun runNext(delay: Long) {
            val action = pending.keys.single()
            assertEquals(delay, pending.remove(action))
            action.run()
        }
    }
}
