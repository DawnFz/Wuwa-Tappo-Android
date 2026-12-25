package cn.ogay.wta.overlay

import kotlin.math.roundToLong

/** Per-slot scale timeline. A quick tap completes its squeeze even if UP arrives before the first frame. */
internal class EmotePress {
    /** Only a successful selection finishes the squeeze after the finger lifts. */
    enum class Action { DOWN, SELECT, CANCEL }

    var scale = 1f
        private set
    private var start = 1f
    private var target = 1f
    private var squeezeEnd = 0f

    /** Continue from the displayed scale on interruption. Return the duration for a linear animator. */
    fun begin(action: Action): Long {
        start = scale
        target = if (action == Action.CANCEL) start else PRESSED
        val remaining = ((start - target) / (1f - PRESSED)).coerceIn(0f, 1f)
        val squeeze = (remaining * PRESS_MS).roundToLong()
        val duration = squeeze + if (action == Action.DOWN) 0L else RELEASE_MS
        squeezeEnd = if (action == Action.DOWN) 1f else squeeze.toFloat() / duration
        return duration.coerceAtLeast(1L)
    }

    /** Ease out into a held press, then gently overshoot by less than two percent on release. */
    fun update(fraction: Float) {
        scale = when {
            fraction <= 0f -> start
            fraction < squeezeEnd -> {
                val rest = 1f - fraction / squeezeEnd
                target + (start - target) * rest * rest
            }
            squeezeEnd == 1f -> target
            else -> {
                val rest = (1f - fraction) / (1f - squeezeEnd)
                1f - (1f - target) * rest * rest * (2.7f * rest - 1.7f)
            }
        }
    }

    /** The next interaction starts at rest after detach or item replacement. */
    fun reset() {
        scale = 1f
    }

    private companion object {
        const val PRESSED = 0.84f
        const val PRESS_MS = 100L
        const val RELEASE_MS = 240L
    }
}
