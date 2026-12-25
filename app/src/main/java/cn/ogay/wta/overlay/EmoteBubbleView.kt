package cn.ogay.wta.overlay

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import android.view.animation.PathInterpolator

/**
 * Floating emote image shown above a pet. Rebuilt from the official 1s
 * "float up" animation: an 80 reference unit emote sheet starts around the
 * pet's upper body, rises while easing out (cubic-bezier(0, 0, .58, 1)),
 * scales 1.0 -> 1.08 and fades to transparent. No paper circle is drawn.
 */
class EmoteBubbleView(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val imageRect = RectF()
    private var bitmap: Bitmap? = null
    private var imageSize = 0f
    private var rise = 0f
    private var easedProgress = 0f
    private var animator: ValueAnimator? = null

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    /**
     * Starts the one-shot animation. [imageSize] and [rise] are in pixels, as
     * returned by [PetOverlayGeometry.emoteBubbleWindow].
     */
    fun play(bitmap: Bitmap, imageSize: Float, rise: Float) {
        this.bitmap = bitmap
        this.imageSize = imageSize
        this.rise = rise
        easedProgress = 0f
        animator?.cancel()
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = DURATION_MS
            interpolator = PathInterpolator(0f, 0f, 0.58f, 1f)
            addUpdateListener { animation ->
                easedProgress = animation.animatedValue as Float
                invalidate()
            }
            start()
        }
        invalidate()
    }

    fun clear() {
        animator?.cancel()
        animator = null
        bitmap = null
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val image = bitmap ?: return
        if (imageSize <= 0f) return
        val eased = easedProgress
        val maxSize = imageSize * PetOverlayGeometry.EMOTE_MAX_SCALE
        val drawSize = imageSize * (1f + (PetOverlayGeometry.EMOTE_MAX_SCALE - 1f) * eased)
        val centerX = width / 2f
        val centerY = maxSize / 2f + rise * (1f - eased)
        val half = drawSize / 2f
        imageRect.set(centerX - half, centerY - half, centerX + half, centerY + half)
        paint.alpha = ((1f - eased) * 255f).toInt().coerceIn(0, 255)
        canvas.drawBitmap(image, null, imageRect, paint)
    }

    private companion object {
        const val DURATION_MS = 1_000L
    }
}
