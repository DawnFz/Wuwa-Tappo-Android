package cn.ogay.wta.overlay

import cn.ogay.wta.core.model.ChestPlace
import cn.ogay.wta.core.model.PetOverlayConfig
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * Pure layout math for the overlay windows. Kept free of Android types so the
 * clamping, rotation and menu hit-testing rules are covered by JVM tests.
 */
object PetOverlayGeometry {
    const val BASE_MIN_DP = 120f
    const val ART_SIZE = 200f
    const val SELF_REFERENCE_WIDTH = ART_SIZE
    const val MEMBER_REFERENCE_WIDTH = ART_SIZE
    const val REFERENCE_HEIGHT = 213f
    const val CHEST_BAR_EXTRA_HEIGHT = 32f
    private const val OLD_EDGE_DP = 8f
    private const val OLD_RIGHT_PADDING = 48f
    const val EMOTE_MAX_SCALE = 1.08f
    const val EMOTE_REFERENCE_SIZE = 80f
    const val EMOTE_MAX_RISE = 102f
    const val EMOTE_CENTER_X = 100f
    const val EMOTE_CENTER_Y = 116f
    const val CHEST_REWARD_MAX_SCALE = 1.06f
    const val CHEST_REWARD_REFERENCE_SIZE = 94f
    const val CHEST_REWARD_MAX_RISE = 96f
    const val CHEST_REWARD_CENTER_X = 100f
    const val CHEST_REWARD_CENTER_Y = 78f
    const val CHEST_REWARD_SIDE_OFFSET_X = 24f
    const val MENU_REFERENCE_WIDTH = 120f
    const val MENU_REFERENCE_HEIGHT = 213f
    const val MENU_LEFT_OFFSET = 28f

    data class PixelSize(val width: Int, val height: Int)

    data class PixelPoint(val x: Int, val y: Int)

    /** Orientation comes from the display before subtracting bars, not from a potentially narrow safe area. */
    data class PixelArea(
        val left: Int, val top: Int, val right: Int, val bottom: Int,
        val landscape: Boolean = right - left > bottom - top,
    )

    /** Full window rectangle plus the image size / travel used by [EmoteBubbleView]. */
    data class EmoteBubbleWindow(
        val x: Int,
        val y: Int,
        val width: Int,
        val height: Int,
        val imageSize: Float,
        val rise: Float,
    )

    /** Both footers end at x=200. Keep the art scale without the old empty right-hand strip. */
    fun petSize(config: PetOverlayConfig, density: Float): PixelSize = memberSize(config.sizePercent, density)

    /** Expands only the self window height when the footer-docked chest bar is shown. */
    fun selfSize(config: PetOverlayConfig, density: Float, showChestBar: Boolean): PixelSize {
        val base = petSize(config, density)
        if (!showChestBar) return base
        val extra = (base.width * CHEST_BAR_EXTRA_HEIGHT / ART_SIZE).roundToInt().coerceAtLeast(1)
        return PixelSize(base.width, base.height + extra)
    }

    /** Share the unrounded artwork size between sizing and edge calculations. */
    private fun artDp(sizePercent: Int): Float = BASE_MIN_DP * sizePercent / 100f

    fun memberSize(sizePercent: Int, density: Float): PixelSize {
        val min = dp(artDp(sizePercent), density).coerceAtLeast(1)
        val height = (min * REFERENCE_HEIGHT / ART_SIZE).roundToInt().coerceAtLeast(1)
        return PixelSize(min, height)
    }

    /** Image load size for an emote: 80 reference units relative to the pet artwork width. */
    fun emoteBubbleImageSize(petWidth: Int, member: Boolean): Int {
        val referenceWidth = if (member) MEMBER_REFERENCE_WIDTH else SELF_REFERENCE_WIDTH
        val size = EMOTE_REFERENCE_SIZE * petWidth.coerceAtLeast(1) / referenceWidth
        return ceil(size).toInt().coerceAtLeast(1)
    }

    /** Image load size for a chest reward: 94 reference units relative to the self pet width. */
    fun chestRewardImageSize(petWidth: Int): Int =
        ceil(CHEST_REWARD_REFERENCE_SIZE * petWidth.coerceAtLeast(1) / SELF_REFERENCE_WIDTH).toInt().coerceAtLeast(1)

    /**
     * The emote starts around the pet's upper body and floats up by up to 102
     * reference units while scaling 1.0 -> 1.08. The window is sized to hold
     * the whole flight path so nothing is clipped; it is clamped to the same
     * safe area as the pet.
     */
    fun emoteBubbleWindow(
        petX: Int,
        petY: Int,
        petWidth: Int,
        member: Boolean,
        offsetX: Float,
        offsetY: Float,
        area: PixelArea,
    ): EmoteBubbleWindow = floatingBubbleWindow(
        petX = petX,
        petY = petY,
        petWidth = petWidth,
        referenceWidth = if (member) MEMBER_REFERENCE_WIDTH else SELF_REFERENCE_WIDTH,
        referenceSize = EMOTE_REFERENCE_SIZE,
        maxScale = EMOTE_MAX_SCALE,
        maxRise = EMOTE_MAX_RISE,
        centerXRef = EMOTE_CENTER_X + offsetX,
        centerYRef = EMOTE_CENTER_Y + offsetY,
        area = area,
    )

    /** Minimal chest reward bubble sharing the emote flight math, biased toward the opened slot. */
    fun chestRewardBubbleWindow(
        petX: Int,
        petY: Int,
        petWidth: Int,
        place: ChestPlace,
        area: PixelArea,
    ): EmoteBubbleWindow {
        val offsetX = if (place == ChestPlace.LEFT) -CHEST_REWARD_SIDE_OFFSET_X else CHEST_REWARD_SIDE_OFFSET_X
        return floatingBubbleWindow(
            petX = petX,
            petY = petY,
            petWidth = petWidth,
            referenceWidth = SELF_REFERENCE_WIDTH,
            referenceSize = CHEST_REWARD_REFERENCE_SIZE,
            maxScale = CHEST_REWARD_MAX_SCALE,
            maxRise = CHEST_REWARD_MAX_RISE,
            centerXRef = CHEST_REWARD_CENTER_X + offsetX,
            centerYRef = CHEST_REWARD_CENTER_Y,
            area = area,
        )
    }

    private fun floatingBubbleWindow(
        petX: Int,
        petY: Int,
        petWidth: Int,
        referenceWidth: Float,
        referenceSize: Float,
        maxScale: Float,
        maxRise: Float,
        centerXRef: Float,
        centerYRef: Float,
        area: PixelArea,
    ): EmoteBubbleWindow {
        val scale = petWidth.coerceAtLeast(1) / referenceWidth
        val imageSize = referenceSize * scale
        val maxSize = imageSize * maxScale
        val centerX = petX + centerXRef * scale
        val centerY = petY + centerYRef * scale
        val width = ceil(maxSize).toInt().coerceAtLeast(1)
        val halfMax = maxSize / 2f
        val availableAbove = (centerY - halfMax - area.top).coerceAtLeast(0f)
        val rise = (maxRise * scale).coerceAtMost(availableAbove)
        val height = ceil(maxSize + rise).toInt().coerceAtLeast(1)
        val left = (centerX - width / 2f).roundToInt()
        val top = (centerY - halfMax - rise).roundToInt()
        return EmoteBubbleWindow(
            x = clampX(left, area, width),
            y = clampY(top, area, height),
            width = width,
            height = height,
            imageSize = imageSize,
            rise = rise,
        )
    }

    private val emoteOffsets = arrayOf(
        -30f to -40f, 4f to -56f, 28f to -38f, -14f to -48f,
        36f to -44f, -38f to -34f, 16f to -60f, -6f to -42f,
    )

    /** The original eight staggered offsets (already include the -50 vertical base shift). */
    fun emoteOffset(index: Int): Pair<Float, Float> = emoteOffsets[Math.floorMod(index, emoteOffsets.size)]

    /** Physical window bounds; the visible pet starts [headroom] pixels below the window origin. */
    internal data class SelfWindow(val x: Int, val y: Int, val size: PixelSize, val headroom: Int)

    private val highestEmote = emoteOffsets.minBy { it.second }

    /** Reserve the highest possible flight once, only when the window cannot intercept touches. */
    internal fun selfWindow(anchor: PixelPoint, size: PixelSize, area: PixelArea, clickThrough: Boolean): SelfWindow {
        if (!clickThrough) return SelfWindow(anchor.x, anchor.y, size, 0)
        val highest = emoteBubbleWindow(
            anchor.x, anchor.y, size.width, member = false, highestEmote.first, highestEmote.second, area,
        )
        val headroom = (anchor.y - highest.y).coerceAtLeast(0)
        return SelfWindow(anchor.x, anchor.y - headroom, PixelSize(size.width, size.height + headroom), headroom)
    }

    /** Menu window keeps the original 120x213 reference aspect relative to the pet scale. */
    fun emoteMenuSize(petWidth: Int): PixelSize {
        val width = (petWidth * MENU_REFERENCE_WIDTH / SELF_REFERENCE_WIDTH).roundToInt().coerceAtLeast(1)
        val height = (petWidth * MENU_REFERENCE_HEIGHT / SELF_REFERENCE_WIDTH).roundToInt().coerceAtLeast(1)
        return PixelSize(width, height)
    }

    /** Menu is anchored to the pet's upper-left, then clamped to the safe area. */
    fun emoteMenuPosition(
        petX: Int,
        petY: Int,
        petWidth: Int,
        menuWidth: Int,
        menuHeight: Int,
        area: PixelArea,
    ): PixelPoint {
        val leftOffset = (petWidth * MENU_LEFT_OFFSET / SELF_REFERENCE_WIDTH).roundToInt()
        val x = clampX(petX - leftOffset, area, menuWidth)
        val y = clampY(petY, area, menuHeight)
        return PixelPoint(x, y)
    }

    /** One third of the old gap from x=200 to the display edge, measured inside the system insets. */
    fun usableArea(
        screenLeft: Int,
        screenTop: Int,
        screenRight: Int,
        screenBottom: Int,
        insetLeft: Int,
        insetTop: Int,
        insetRight: Int,
        insetBottom: Int,
        density: Float,
        sizePercent: Int = PetOverlayConfig.DEFAULT_SIZE_PERCENT,
        cutoutTop: Int = 0,
    ): PixelArea {
        val landscape = screenRight - screenLeft > screenBottom - screenTop
        val oldGap = OLD_EDGE_DP + artDp(sizePercent) * OLD_RIGHT_PADDING / ART_SIZE
        val margin = dp(oldGap / 3f, density)
        val left = screenLeft + insetLeft + margin
        // A full-screen game's overlay context can still report a hidden, oversized status bar.
        val top = screenTop + (if (landscape) cutoutTop else maxOf(insetTop, cutoutTop)) + margin
        return PixelArea(
            left = left,
            top = top,
            right = maxOf(left, screenRight - insetRight - margin),
            bottom = maxOf(top, screenBottom - insetBottom - margin),
            landscape = landscape,
        )
    }

    /** The initial attach and later layout passes must select the same stored orientation. */
    fun position(config: PetOverlayConfig, area: PixelArea, size: PixelSize): PixelPoint = PixelPoint(
        xForFraction(area, size.width, if (area.landscape) config.landscapeXFraction else config.xFraction),
        yForFraction(area, size.height, if (area.landscape) config.landscapeYFraction else config.yFraction),
    )

    fun xForFraction(area: PixelArea, windowWidth: Int, fraction: Float): Int {
        val start = area.left
        val end = maxOf(start, area.right - windowWidth)
        return (start + (end - start) * fraction.coerceIn(0f, 1f)).roundToInt()
    }

    fun yForFraction(area: PixelArea, windowHeight: Int, fraction: Float): Int {
        val start = area.top
        val end = maxOf(start, area.bottom - windowHeight)
        return (start + (end - start) * fraction.coerceIn(0f, 1f)).roundToInt()
    }

    fun xFractionFor(x: Int, area: PixelArea, windowWidth: Int): Float {
        val start = area.left
        val end = maxOf(start, area.right - windowWidth)
        if (end == start) return PetOverlayConfig.DEFAULT_X_FRACTION
        return ((x.coerceIn(start, end) - start).toFloat() / (end - start)).coerceIn(0f, 1f)
    }

    fun yFractionFor(y: Int, area: PixelArea, windowHeight: Int): Float {
        val start = area.top
        val end = maxOf(start, area.bottom - windowHeight)
        if (end == start) return PetOverlayConfig.DEFAULT_Y_FRACTION
        return ((y.coerceIn(start, end) - start).toFloat() / (end - start)).coerceIn(0f, 1f)
    }

    fun clampX(x: Int, area: PixelArea, windowWidth: Int): Int {
        val start = area.left
        val end = maxOf(start, area.right - windowWidth)
        return x.coerceIn(start, end)
    }

    fun clampY(y: Int, area: PixelArea, windowHeight: Int): Int {
        val start = area.top
        val end = maxOf(start, area.bottom - windowHeight)
        return y.coerceIn(start, end)
    }

    fun dp(value: Float, density: Float): Int = (value * density + 0.5f).toInt()
}

/** One gesture, shared by both window types. Keep the initial pointer origin even at a clamped edge. */
internal class PetDrag(
    private val originX: Int, private val originY: Int, private val downX: Float, private val downY: Float,
    private val landscape: Boolean = false,
) {
    var x = originX
        private set
    var y = originY
        private set

    /** Reject late moves and drops even if metrics changed before the configuration callback arrived. */
    fun belongsTo(area: PetOverlayGeometry.PixelArea): Boolean = area.landscape == landscape

    /** Ignore subpixel motion and redundant layout submissions while pushing against a screen edge. */
    fun move(rawX: Float, rawY: Float, area: PetOverlayGeometry.PixelArea, width: Int, height: Int): Boolean {
        if (!belongsTo(area)) return false
        val nextX = PetOverlayGeometry.clampX(originX + (rawX - downX).roundToInt(), area, width)
        val nextY = PetOverlayGeometry.clampY(originY + (rawY - downY).roundToInt(), area, height)
        if (x == nextX && y == nextY) return false
        x = nextX
        y = nextY
        return true
    }
}
