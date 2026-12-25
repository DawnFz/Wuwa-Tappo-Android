package cn.ogay.wta.core.media

/** Pure bitmap sampling calculation, kept free of Android classes for tests. */
object ImageSampling {
    fun calculateInSampleSize(
        width: Int,
        height: Int,
        requestedWidth: Int,
        requestedHeight: Int,
    ): Int {
        if (width <= 0 || height <= 0 || requestedWidth <= 0 || requestedHeight <= 0) return 1
        var sampleSize = 1
        while (width / (sampleSize * 2) >= requestedWidth &&
            height / (sampleSize * 2) >= requestedHeight
        ) {
            sampleSize *= 2
        }
        return sampleSize
    }
}
