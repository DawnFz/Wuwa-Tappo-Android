package cn.ogay.wta.core.ui

import kotlin.math.abs

/** Determines the neighbor page index during a horizontal swipe, or null at edges. */
internal fun swipeTargetIndex(current: Int, count: Int, dragDx: Float, rtl: Boolean): Int? {
    if (count <= 1 || dragDx == 0f) return null
    val step = if ((dragDx < 0f) != rtl) 1 else -1
    return (current + step).takeIf { it in 0 until count }
}

/** Commits a swipe on either sufficient distance or a same-direction fling. */
internal fun shouldCommitSwipe(
    dragDx: Float,
    velocityX: Float,
    widthPx: Int,
    minFlingVelocityPx: Float,
): Boolean {
    if (widthPx <= 0 || dragDx == 0f) return false
    val absDx = abs(dragDx)
    if (abs(velocityX) >= minFlingVelocityPx) {
        return velocityX * dragDx > 0f && absDx >= widthPx * 0.06f
    }
    return absDx >= widthPx * 0.30f
}

/** Bounded elastic resistance when dragging past the first or last page. */
internal fun dampEdgeDrag(dragDx: Float, widthPx: Int): Float {
    if (widthPx <= 0 || dragDx == 0f) return 0f
    val absDx = abs(dragDx)
    val damped = widthPx * 0.08f * (absDx / (absDx + widthPx * 0.35f))
    return if (dragDx < 0f) -damped else damped
}

internal fun swipeProgress(dragDx: Float, widthPx: Int): Float =
    if (widthPx <= 0) 0f else (abs(dragDx) / widthPx.toFloat()).coerceIn(0f, 1f)

internal fun swipeOutgoingAlpha(progress: Float): Float = 1f - 0.18f * progress.coerceIn(0f, 1f)

internal fun swipeIncomingAlpha(progress: Float): Float = 0.82f + 0.18f * progress.coerceIn(0f, 1f)

internal fun swipeIncomingTranslationX(dragDx: Float, widthPx: Int, incomingFromRight: Boolean): Float =
    if (incomingFromRight) widthPx + dragDx else -widthPx + dragDx

/** Returns -1f to slide outgoing left (incoming from right), or +1f for the reverse. */
internal fun tabSlideDirection(from: Int, to: Int, rtl: Boolean): Float =
    if ((to > from) != rtl) -1f else 1f

internal fun settleDurationMs(remainingFraction: Float): Long =
    (140f + 110f * remainingFraction.coerceIn(0f, 1f)).toLong()
