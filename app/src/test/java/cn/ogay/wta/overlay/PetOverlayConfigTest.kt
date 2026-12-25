package cn.ogay.wta.overlay

import cn.ogay.wta.core.model.PetOverlayConfig
import org.junit.Assert.assertEquals
import org.junit.Test

class PetOverlayConfigTest {
    @Test
    fun sanitizedClampsSizeOpacityAndFractions() {
        val sanitized = PetOverlayConfig(
            enabled = true,
            clickThrough = true,
            sizePercent = 999,
            opacityPercent = 1,
            xFraction = 4f,
            yFraction = -2f,
        ).sanitized()

        assertEquals(true, sanitized.enabled)
        assertEquals(true, sanitized.clickThrough)
        assertEquals(PetOverlayConfig.MAX_SIZE_PERCENT, sanitized.sizePercent)
        assertEquals(PetOverlayConfig.MIN_OPACITY_PERCENT, sanitized.opacityPercent)
        assertEquals(1f, sanitized.xFraction, 0f)
        assertEquals(0f, sanitized.yFraction, 0f)
    }

    @Test
    fun sanitizedRepairsNonFiniteAndTooSmallValues() {
        val sanitized = PetOverlayConfig(
            sizePercent = 1,
            opacityPercent = 500,
            xFraction = Float.NaN,
            yFraction = Float.POSITIVE_INFINITY,
        ).sanitized()

        assertEquals(PetOverlayConfig.MIN_SIZE_PERCENT, sanitized.sizePercent)
        assertEquals(PetOverlayConfig.MAX_OPACITY_PERCENT, sanitized.opacityPercent)
        assertEquals(PetOverlayConfig.DEFAULT_X_FRACTION, sanitized.xFraction, 0f)
        assertEquals(PetOverlayConfig.DEFAULT_Y_FRACTION, sanitized.yFraction, 0f)
    }

    /** The whole 60–150% slider range must survive storage sanitization, including old 80% settings. */
    @Test
    fun sixtyPercentIsTheNewSizeFloor() {
        for (percent in 60..150) {
            assertEquals(percent, PetOverlayConfig(sizePercent = percent).sanitized().sizePercent)
        }
        assertEquals(60, PetOverlayConfig(sizePercent = 59).sanitized().sizePercent)
        assertEquals(150, PetOverlayConfig(sizePercent = 151).sanitized().sizePercent)
    }

    /** Only the self window in pass-through mode is capped by the system limit. */
    @Test
    fun passThroughOpacityUsesTheSystemLimitWithoutChangingSettings() {
        val config = PetOverlayConfig(clickThrough = true)
        assertEquals(0.72f, config.selfWindowOpacity(0.72f), 0f)
        assertEquals(1f, config.opacity, 0f)
        assertEquals(1f, config.copy(clickThrough = false).selfWindowOpacity(0.72f), 0f)
        assertEquals(0.4f, config.copy(opacityPercent = 40).selfWindowOpacity(0.72f), 0f)
    }

    /** All inline content shares the one capped surface, including while a bubble is fading. */
    @Test
    fun automaticBubbleAndSelfRespectTheCombinedSystemLimit() {
        for (percent in 40..100) {
            val pet = PetOverlayConfig(clickThrough = true, opacityPercent = percent)
            for (limit in listOf(0f, 0.01f, 0.4f, 0.72f, 0.8f, 1f)) {
                val expected = minOf(pet.opacity, limit)
                for (chance in listOf(0, 1, 100)) {
                    val configured = pet.copy(tapEmotePercent = chance)
                    assertEquals(expected, configured.selfWindowOpacity(limit), 0f)
                    assertEquals(pet.opacity, configured.copy(clickThrough = false).selfWindowOpacity(limit), 0f)
                }
            }
        }
    }

    @Test
    fun opacityIsAFraction() {
        assertEquals(0.4f, PetOverlayConfig(opacityPercent = 40).opacity, 0f)
        assertEquals(1f, PetOverlayConfig(opacityPercent = 100).opacity, 0f)
    }
}
