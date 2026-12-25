package cn.ogay.wta.overlay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Test the scale fed to the menu's layers without depending on Android frame cadence. */
class EmotePressTest {
    private val press = EmotePress()

    /** Even a zero-frame tap must visibly compress before returning, never snap straight back to rest. */
    @Test
    fun quickTapCompletesItsPressAndSettlesGently() {
        press.begin(EmotePress.Action.DOWN)
        val duration = press.begin(EmotePress.Action.SELECT)
        assertEquals(340L, duration)
        val samples = (0..duration.toInt()).map { ms ->
            press.update(ms.toFloat() / duration)
            press.scale
        }
        assertEquals(1f, samples.first(), 0f)
        assertTrue(samples[50] in 0.85f..0.95f)
        assertEquals(0.84f, samples[100], 0.0001f)
        assertTrue(samples.max() in 1.01f..1.02f)
        assertTrue(samples.zipWithNext().all { (a, b) -> kotlin.math.abs(a - b) < 0.004f })
        assertEquals(1f, samples.last(), 0f)
    }

    /** A long hold has no idle animation; another tap during release starts at the scale on screen. */
    @Test
    fun holdAndRetapDoNotJump() {
        assertEquals(100L, press.begin(EmotePress.Action.DOWN))
        press.update(1f)
        assertEquals(0.84f, press.scale, 0f)
        assertEquals(240L, press.begin(EmotePress.Action.SELECT))
        press.update(0f)
        assertEquals(0.84f, press.scale, 0f)
        press.update(0.15f)
        val before = press.scale
        assertTrue(before > 0.84f && before < 1f)
        press.begin(EmotePress.Action.DOWN)
        press.update(0f)
        assertEquals(before, press.scale, 0f)
        press.update(1f)
        assertEquals(0.84f, press.scale, 0f)
    }

    /** A cancelled tap returns directly from its partial squeeze, and a detached button forgets it. */
    @Test
    fun cancellingDoesNotFinishTheSelectionPulse() {
        press.begin(EmotePress.Action.DOWN)
        press.update(0.25f)
        val before = press.scale
        assertEquals(240L, press.begin(EmotePress.Action.CANCEL))
        press.update(0f)
        assertEquals(before, press.scale, 0f)
        press.update(0.1f)
        assertTrue(press.scale > before)
        press.reset()
        assertEquals(1f, press.scale, 0f)
        press.begin(EmotePress.Action.DOWN)
        press.update(0f)
        assertEquals(1f, press.scale, 0f)
    }
}
