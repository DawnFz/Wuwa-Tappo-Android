package cn.ogay.wta.feature.synthesis

import org.junit.Assert.assertEquals
import org.junit.Test

/** Lock down the artwork placement used by the real synthesis slot view. */
class SynthesisSlotGeometryTest {
    /** Enlarging the sprite must preserve the tile's vertical center. */
    @Test
    fun enlargedArtworkKeepsTheTileCenter() {
        val height = SynthesisSlotGeometry.REFERENCE_HEIGHT
        val scaledHeight = height * SynthesisSlotGeometry.ART_SCALE
        assertEquals(height / 2f, SynthesisSlotGeometry.artworkTop() + scaledHeight / 2f, 0.001f)
    }

    /** Keep the original tile and artwork scale while removing the extra upward shift. */
    @Test
    fun referenceDimensionsAndZoomStayUnchanged() {
        assertEquals(79f, SynthesisSlotGeometry.REFERENCE_WIDTH, 0f)
        assertEquals(75f, SynthesisSlotGeometry.REFERENCE_HEIGHT, 0f)
        assertEquals(66f, SynthesisSlotGeometry.ADD_SIZE, 0f)
        assertEquals(1.10f, SynthesisSlotGeometry.ART_SCALE, 0f)
        assertEquals(-3.75f, SynthesisSlotGeometry.artworkTop(), 0.001f)
    }
}
