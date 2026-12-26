package cn.ogay.wta.overlay

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.text.TextPaint
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator
import android.view.animation.PathInterpolator
import androidx.core.content.res.ResourcesCompat
import cn.ogay.wta.R

/**
 * Minimal emote-style chest reward bubble: a rarity-tinted rounded tile with the
 * reward artwork (and a tiny "new" badge for first-time unlocks) that pops in and
 * floats up using the same ease-out curve as [EmoteBubbleView]. Zero onDraw allocations.
 */
internal class ChestRewardBubbleView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {
    private val frameFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(248, 255, 244, 222)
    }
    private val frameStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.rgb(142, 94, 67)
    }
    private val tileFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(244, 225, 200)
    }
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val newBadgeFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(194, 91, 74)
    }
    private val newBadgeStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.rgb(255, 244, 222)
    }
    private val newBadgeText = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        typeface = ResourcesCompat.getFont(context, R.font.wuwa_bold)
        textAlign = Paint.Align.CENTER
    }

    private val frameRect = RectF()
    private val tileRect = RectF()
    private val imageRect = RectF()
    private val riseInterpolator = PathInterpolator(0f, 0f, 0.58f, 1f)

    private var icon: Bitmap? = null
    private var tileSize = 0f
    private var rise = 0f
    private var showNew = false
    private var newText = ""
    private var fraction = 1f
    private var animator: ValueAnimator? = null

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun play(
        bitmap: Bitmap?,
        tileSize: Float,
        rise: Float,
        rarityColor: Int,
        showNewTag: Boolean,
        newLabel: String,
        durationMs: Long = DURATION_MS,
    ) {
        animator?.cancel()
        icon = bitmap
        this.tileSize = tileSize
        this.rise = rise
        tileFill.color = rarityColor
        showNew = showNewTag
        newText = newLabel
        if (!ValueAnimator.areAnimatorsEnabled()) {
            fraction = 0.5f
            alpha = 1f
            invalidate()
            return
        }
        fraction = 0f
        alpha = 0f
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = durationMs
            interpolator = LinearInterpolator()
            addUpdateListener { anim ->
                fraction = anim.animatedFraction
                alpha = when {
                    fraction < 0.10f -> (fraction / 0.10f).coerceIn(0f, 1f)
                    fraction > 0.72f -> (1f - (fraction - 0.72f) / 0.28f).coerceIn(0f, 1f)
                    else -> 1f
                }
                invalidate()
            }
        }
        animator?.start()
        invalidate()
    }

    fun clear() {
        animator?.cancel()
        animator = null
        alpha = 1f
        icon = null
        tileSize = 0f
        rise = 0f
        showNew = false
        newText = ""
    }

    override fun onDetachedFromWindow() {
        animator?.cancel()
        animator = null
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        if (width <= 0 || height <= 0 || tileSize <= 0f || alpha <= 0f) return
        val scaleFactor = when {
            fraction < 0.14f -> {
                val inv = 1f - (fraction / 0.14f).coerceIn(0f, 1f)
                val eased = 1f - inv * inv * inv
                0.78f + 0.26f * eased
            }
            fraction < 0.26f -> 1.04f - 0.04f * ((fraction - 0.14f) / 0.12f)
            else -> 1f + (PetOverlayGeometry.CHEST_REWARD_MAX_SCALE - 1f) * ((fraction - 0.26f) / 0.74f)
        }
        val riseProgress = riseInterpolator.getInterpolation(fraction)
        val maxSize = tileSize * PetOverlayGeometry.CHEST_REWARD_MAX_SCALE
        val drawSize = tileSize * scaleFactor
        val centerX = width / 2f
        val centerY = maxSize / 2f + rise * (1f - riseProgress)

        val strokeW = drawSize * 0.025f
        val frameHalf = (drawSize - strokeW) / 2f
        frameRect.set(centerX - frameHalf, centerY - frameHalf, centerX + frameHalf, centerY + frameHalf)
        val frameRadius = drawSize * 0.24f
        canvas.drawRoundRect(frameRect, frameRadius, frameRadius, frameFill)
        frameStroke.strokeWidth = strokeW
        canvas.drawRoundRect(frameRect, frameRadius, frameRadius, frameStroke)

        val tileInset = drawSize * 0.065f
        tileRect.set(
            frameRect.left + tileInset,
            frameRect.top + tileInset,
            frameRect.right - tileInset,
            frameRect.bottom - tileInset,
        )
        val tileRadius = drawSize * 0.18f
        canvas.drawRoundRect(tileRect, tileRadius, tileRadius, tileFill)

        val bmp = icon
        if (bmp != null && !bmp.isRecycled && bmp.width > 0 && bmp.height > 0) {
            val artInset = drawSize * 0.07f
            val innerW = (tileRect.width() - artInset * 2f).coerceAtLeast(1f)
            val innerH = (tileRect.height() - artInset * 2f).coerceAtLeast(1f)
            val imgScale = minOf(innerW / bmp.width, innerH / bmp.height)
            val drawW = bmp.width * imgScale
            val drawH = bmp.height * imgScale
            val drawLeft = tileRect.centerX() - drawW / 2f
            val drawTop = tileRect.centerY() - drawH / 2f
            imageRect.set(drawLeft, drawTop, drawLeft + drawW, drawTop + drawH)
            canvas.drawBitmap(bmp, null, imageRect, bitmapPaint)
        }

        if (showNew && newText.isNotEmpty()) {
            val badgeRadius = drawSize * 0.155f
            val badgeCx = frameRect.right - badgeRadius * 0.92f
            val badgeCy = frameRect.top + badgeRadius * 0.92f
            canvas.drawCircle(badgeCx, badgeCy, badgeRadius, newBadgeFill)
            newBadgeStroke.strokeWidth = drawSize * 0.024f
            canvas.drawCircle(badgeCx, badgeCy, badgeRadius, newBadgeStroke)
            newBadgeText.textSize = badgeRadius * 1.15f
            val textBaseline = badgeCy - (newBadgeText.ascent() + newBadgeText.descent()) / 2f
            canvas.drawText(newText, badgeCx, textBaseline, newBadgeText)
        }
    }

    companion object {
        const val DURATION_MS = 1_800L
    }
}
