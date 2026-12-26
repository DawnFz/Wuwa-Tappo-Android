package cn.ogay.wta.core.ui

import android.graphics.Path
import android.graphics.RectF
import kotlin.math.min

/**
 * Traces a rounded rectangle clockwise starting from top-center (12 o'clock)
 * so [android.graphics.PathMeasure.getSegment] progresses naturally around the border.
 */
internal fun buildClockwiseRoundedRectPath(out: Path, rect: RectF, radius: Float) {
    val r = radius.coerceIn(0f, min(rect.width(), rect.height()) * 0.5f)
    val left = rect.left
    val top = rect.top
    val right = rect.right
    val bottom = rect.bottom
    val cx = rect.centerX()

    out.reset()
    out.moveTo(cx, top)
    out.lineTo(right - r, top)
    if (r > 0f) out.arcTo(right - 2f * r, top, right, top + 2f * r, -90f, 90f, false)
    out.lineTo(right, bottom - r)
    if (r > 0f) out.arcTo(right - 2f * r, bottom - 2f * r, right, bottom, 0f, 90f, false)
    out.lineTo(left + r, bottom)
    if (r > 0f) out.arcTo(left, bottom - 2f * r, left + 2f * r, bottom, 90f, 90f, false)
    out.lineTo(left, top + r)
    if (r > 0f) out.arcTo(left, top, left + 2f * r, top + 2f * r, 180f, 90f, false)
    out.close()
}
