package cn.ogay.wta.overlay

import android.animation.ValueAnimator
import android.view.animation.AccelerateDecelerateInterpolator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * Pure deterministic anti-burn-in path on a 6x6 grid (10dp x 10dp at 2dp per step).
 * Every consecutive step (including wrap-around) moves exactly one cell along one axis,
 * and corner-pinned anchors automatically shift the window inward so all 36 cells remain usable.
 */
internal object BurnInShift {
    const val INTERVAL_MS = 75_000L
    const val GLIDE_MS = 750L
    const val STEP_DP = 2f
    const val MAX_GRID_INDEX = 5

    val PATH: List<Pair<Int, Int>> = buildList {
        for (x in 0..5) add(x to 0)
        for (x in 5 downTo 1) add(x to 1)
        for (x in 1..5) add(x to 2)
        for (x in 5 downTo 1) add(x to 3)
        for (x in 1..5) add(x to 4)
        for (x in 5 downTo 0) add(x to 5)
        for (y in 4 downTo 1) add(0 to y)
    }

    private val INDEX_BY_CELL: Map<Pair<Int, Int>, Int> = PATH.withIndex().associate { (index, cell) -> cell to index }

    private data class AxisPlan(val origin: Int, val step: Int, val grid: Int)

    fun pointFor(
        anchor: PetOverlayGeometry.PixelPoint,
        area: PetOverlayGeometry.PixelArea,
        size: PetOverlayGeometry.PixelSize,
        density: Float,
        stepCount: Int,
        reverse: Boolean = false,
    ): PetOverlayGeometry.PixelPoint {
        val minX = area.left
        val maxX = maxOf(minX, area.right - size.width)
        val minY = area.top
        val maxY = maxOf(minY, area.bottom - size.height)
        val clampedX = anchor.x.coerceIn(minX, maxX)
        val clampedY = anchor.y.coerceIn(minY, maxY)
        if (stepCount <= 0) return PetOverlayGeometry.PixelPoint(clampedX, clampedY)

        val stepPx = PetOverlayGeometry.dp(STEP_DP, density).coerceAtLeast(1)
        val xPlan = axisPlan(clampedX, minX, maxX, stepPx)
        val yPlan = axisPlan(clampedY, minY, maxY, stepPx)
        val startIndex = INDEX_BY_CELL[xPlan.grid to yPlan.grid] ?: 0
        val delta = if (reverse) -stepCount else stepCount
        val (gx, gy) = PATH[Math.floorMod(startIndex + delta, PATH.size)]
        val nextX = (xPlan.origin + gx * xPlan.step).coerceIn(minX, maxX)
        val nextY = (yPlan.origin + gy * yPlan.step).coerceIn(minY, maxY)
        return PetOverlayGeometry.PixelPoint(nextX, nextY)
    }

    private fun axisPlan(clamped: Int, min: Int, max: Int, stepPx: Int): AxisPlan {
        val step = minOf(stepPx, (max - min) / MAX_GRID_INDEX)
        if (step <= 0) return AxisPlan(origin = clamped, step = 0, grid = 0)
        val span = step * MAX_GRID_INDEX
        val minGrid = ceil((clamped - (max - span)).toDouble() / step).toInt().coerceIn(0, MAX_GRID_INDEX)
        val maxGrid = floor((clamped - min).toDouble() / step).toInt().coerceIn(0, MAX_GRID_INDEX)
        val grid = if (minGrid <= maxGrid) {
            2.coerceIn(minGrid, maxGrid)
        } else {
            ((clamped - min).toFloat() / step).roundToInt().coerceIn(0, MAX_GRID_INDEX)
        }
        val origin = (clamped - grid * step).coerceIn(min, max - span)
        return AxisPlan(origin = origin, step = step, grid = grid)
    }
}

/** Cancellable periodic timer with no wake locks, alarms, or catch-up ticks. */
internal class BurnInTicker(
    private val scope: CoroutineScope,
    private val intervalMs: Long = BurnInShift.INTERVAL_MS,
    private val onStep: () -> Unit,
) {
    private var job: Job? = null

    fun setActive(active: Boolean) {
        if (active) {
            if (job?.isActive == true) return
            job = scope.launch {
                while (isActive) {
                    delay(intervalMs)
                    onStep()
                }
            }
        } else {
            job?.cancel()
            job = null
        }
    }
}

/** Smoothly glides an overlay window and emits only when integer pixel coordinates change. */
internal class WindowGlide(private val durationMs: Long = BurnInShift.GLIDE_MS) {
    private val interpolator = AccelerateDecelerateInterpolator()
    private var animator: ValueAnimator? = null

    fun glideTo(fromX: Int, fromY: Int, toX: Int, toY: Int, onStep: (Int, Int) -> Unit) {
        cancel()
        if ((fromX == toX && fromY == toY) || !ValueAnimator.areAnimatorsEnabled()) {
            onStep(toX, toY)
            return
        }
        var lastX = fromX
        var lastY = fromY
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = durationMs
            this.interpolator = this@WindowGlide.interpolator
            addUpdateListener { anim ->
                val t = anim.animatedValue as Float
                val nextX = (fromX + (toX - fromX) * t).roundToInt()
                val nextY = (fromY + (toY - fromY) * t).roundToInt()
                if (nextX != lastX || nextY != lastY) {
                    lastX = nextX
                    lastY = nextY
                    onStep(nextX, nextY)
                }
            }
            start()
        }
    }

    fun cancel() {
        animator?.cancel()
        animator = null
    }
}
