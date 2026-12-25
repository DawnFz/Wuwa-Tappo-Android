package cn.ogay.wta.feature.synthesis

/** Reference-space geometry shared by the synthesis slots and their artwork. */
internal object SynthesisSlotGeometry {
    const val REFERENCE_WIDTH = 79f
    const val REFERENCE_HEIGHT = 75f
    const val ADD_SIZE = 66f
    const val ART_SCALE = 1.10f

    /** Center the enlarged image without the former extra upward translation. */
    fun artworkTop(): Float = REFERENCE_HEIGHT * (1f - ART_SCALE) / 2f
}
