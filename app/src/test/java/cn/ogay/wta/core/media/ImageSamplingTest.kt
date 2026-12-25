package cn.ogay.wta.core.media

import org.junit.Assert.assertEquals
import org.junit.Test

class ImageSamplingTest {
    @Test
    fun halvesDimensionsUntilBothConstraintsAreMet() {
        assertEquals(4, ImageSampling.calculateInSampleSize(4000, 2000, 500, 500))
        assertEquals(2, ImageSampling.calculateInSampleSize(1000, 1000, 500, 500))
    }

    @Test
    fun neverUpscalesOrSubsamplesInvalidDimensions() {
        assertEquals(1, ImageSampling.calculateInSampleSize(200, 200, 500, 500))
        assertEquals(1, ImageSampling.calculateInSampleSize(0, 200, 500, 500))
        assertEquals(1, ImageSampling.calculateInSampleSize(200, 200, 0, 100))
    }
}
