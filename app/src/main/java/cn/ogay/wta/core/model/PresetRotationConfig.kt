package cn.ogay.wta.core.model

/** Unit tier for scheduled account preset rotation. */
enum class PresetRotationUnit {
    MINUTES,
    HOURS,
}

/** Order policy for choosing the next saved preset. */
enum class PresetRotationOrder {
    SEQUENTIAL,
    RANDOM,
}

/**
 * Persistent configuration and schedule anchor for automatic preset rotation.
 * Each unit tier remembers its own slider value so switching between minutes
 * and hours does not discard the user's previous choice.
 */
data class PresetRotationConfig(
    val enabled: Boolean = false,
    val unit: PresetRotationUnit = PresetRotationUnit.MINUTES,
    val minutes: Int = DEFAULT_MINUTES,
    val hours: Int = DEFAULT_HOURS,
    val order: PresetRotationOrder = PresetRotationOrder.SEQUENTIAL,
    val nextRotateAtMs: Long = 0L,
    val lastPresetId: Int = 0,
) {
    fun sanitized(): PresetRotationConfig = copy(
        minutes = snapMinutes(minutes),
        hours = hours.coerceIn(MIN_HOURS, MAX_HOURS),
        nextRotateAtMs = nextRotateAtMs.coerceAtLeast(0L),
        lastPresetId = lastPresetId.coerceAtLeast(0),
    )

    val intervalMs: Long
        get() = when (unit) {
            PresetRotationUnit.MINUTES -> snapMinutes(minutes) * MINUTE_MS
            PresetRotationUnit.HOURS -> hours.coerceIn(MIN_HOURS, MAX_HOURS) * HOUR_MS
        }

    val activeValue: Int
        get() = when (unit) {
            PresetRotationUnit.MINUTES -> snapMinutes(minutes)
            PresetRotationUnit.HOURS -> hours.coerceIn(MIN_HOURS, MAX_HOURS)
        }

    companion object {
        const val MIN_MINUTES = 5
        const val MAX_MINUTES = 60
        const val MINUTE_STEP = 5
        const val DEFAULT_MINUTES = 30
        const val MIN_HOURS = 1
        const val MAX_HOURS = 24
        const val DEFAULT_HOURS = 2

        const val MINUTE_SLIDER_MAX = (MAX_MINUTES - MIN_MINUTES) / MINUTE_STEP
        const val HOUR_SLIDER_MAX = MAX_HOURS - MIN_HOURS

        private const val MINUTE_MS = 60_000L
        private const val HOUR_MS = 3_600_000L

        fun snapMinutes(value: Int): Int {
            val clamped = value.coerceIn(MIN_MINUTES, MAX_MINUTES)
            val step = ((clamped - MIN_MINUTES) + MINUTE_STEP / 2) / MINUTE_STEP
            return (MIN_MINUTES + step * MINUTE_STEP).coerceIn(MIN_MINUTES, MAX_MINUTES)
        }

        fun minutesForStep(step: Int): Int =
            MIN_MINUTES + step.coerceIn(0, MINUTE_SLIDER_MAX) * MINUTE_STEP

        fun stepForMinutes(minutes: Int): Int =
            ((snapMinutes(minutes) - MIN_MINUTES) / MINUTE_STEP).coerceIn(0, MINUTE_SLIDER_MAX)

        fun hoursForStep(step: Int): Int =
            MIN_HOURS + step.coerceIn(0, HOUR_SLIDER_MAX)

        fun stepForHours(hours: Int): Int =
            (hours.coerceIn(MIN_HOURS, MAX_HOURS) - MIN_HOURS).coerceIn(0, HOUR_SLIDER_MAX)
    }
}
