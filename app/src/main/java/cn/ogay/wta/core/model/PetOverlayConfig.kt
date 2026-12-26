package cn.ogay.wta.core.model

import kotlin.random.Random

/** Which parts of the pet a random change may replace. */
enum class OutfitMode { FULL, CHARACTER, ACCESSORY }

/** Mutually exclusive sources of automatic self-pet reactions. */
internal enum class PetInput { PET, SCREEN }

/**
 * Persistent display settings for the desktop pet overlay. Values are stored as
 * fractions of the free screen space so the pet keeps its relative position
 * within each orientation and across different screen sizes.
 */
data class PetOverlayConfig(
    val enabled: Boolean = false,
    val clickThrough: Boolean = false,
    val sizePercent: Int = DEFAULT_SIZE_PERCENT,
    val opacityPercent: Int = DEFAULT_OPACITY_PERCENT,
    val xFraction: Float = DEFAULT_X_FRACTION,
    val yFraction: Float = DEFAULT_Y_FRACTION,
    val restoreOnBoot: Boolean = true,
    val tapEmotePercent: Int = 0,
    val outfitMode: OutfitMode = OutfitMode.FULL,
    val rotateLocally: Boolean = false,
    val burnInShift: Boolean = true,
    val alwaysShowChest: Boolean = false,
    // The original x/y fields remain the portrait anchor for existing installations.
    val landscapeXFraction: Float = DEFAULT_X_FRACTION,
    val landscapeYFraction: Float = DEFAULT_Y_FRACTION,
) {
    /** Updating the package is independent of the user's boot preference. */
    fun shouldRestore(afterBoot: Boolean): Boolean = enabled && (!afterBoot || restoreOnBoot)

    /** A live screen reader owns the roll even if that very finger also clicks the pet on release. */
    internal fun tapEmote(
        ids: List<Int>,
        random: Random = Random.Default,
        source: PetInput = PetInput.PET,
        counting: Boolean = false,
    ): Int? {
        if (!enabled || tapEmotePercent <= 0 || ids.isEmpty()) return null
        if (counting != (source == PetInput.SCREEN) || (!counting && clickThrough)) return null
        if (random.nextInt(100) >= tapEmotePercent) return null
        return ids.filter { it > 0 }.distinct().randomOrNull(random)
    }

    /** Only the orientation in which a drag completed receives its new anchor. */
    fun withPosition(x: Float, y: Float, landscape: Boolean): PetOverlayConfig =
        if (landscape) copy(landscapeXFraction = x, landscapeYFraction = y) else copy(xFraction = x, yFraction = y)

    fun sanitized(): PetOverlayConfig = copy(
        tapEmotePercent = tapEmotePercent.coerceIn(0, 100),
        sizePercent = sizePercent.coerceIn(MIN_SIZE_PERCENT, MAX_SIZE_PERCENT),
        opacityPercent = opacityPercent.coerceIn(MIN_OPACITY_PERCENT, MAX_OPACITY_PERCENT),
        xFraction = finiteFraction(xFraction, DEFAULT_X_FRACTION),
        yFraction = finiteFraction(yFraction, DEFAULT_Y_FRACTION),
        landscapeXFraction = finiteFraction(landscapeXFraction, DEFAULT_X_FRACTION),
        landscapeYFraction = finiteFraction(landscapeYFraction, DEFAULT_Y_FRACTION),
    )

    val opacity: Float
        get() = opacityPercent / 100f

    /** Inline emotes never change the single pass-through window's obscuring opacity. */
    fun selfWindowOpacity(systemLimit: Float): Float =
        if (clickThrough) minOf(opacity, systemLimit.coerceIn(0f, 1f)) else opacity

    companion object {
        const val MIN_SIZE_PERCENT = 60
        const val MAX_SIZE_PERCENT = 150
        const val MIN_OPACITY_PERCENT = 40
        const val MAX_OPACITY_PERCENT = 100
        const val DEFAULT_SIZE_PERCENT = 100
        const val DEFAULT_OPACITY_PERCENT = 100
        const val DEFAULT_X_FRACTION = 1f
        const val DEFAULT_Y_FRACTION = 1f

        private fun finiteFraction(value: Float, fallback: Float): Float =
            if (value.isFinite()) value.coerceIn(0f, 1f) else fallback
    }
}
