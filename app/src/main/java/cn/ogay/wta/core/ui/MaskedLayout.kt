package cn.ogay.wta.core.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF

/**
 * Clips its children with an alpha mask (the original preset/card/artwork
 * masks) without decoding or creating a second bitmap.
 */
class MaskedLayout(
    context: Context,
    referenceWidth: Float,
    referenceHeight: Float,
    maskRes: Int,
    private val drawPlate: Boolean = false,
) : ReferenceLayout(context, referenceWidth, referenceHeight) {
    private var mask: Bitmap? = null
    private var currentMaskRes = maskRes
    private val maskPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
        xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
    }
    private val rect = RectF()

    init {
        // Artwork may be zoomed past the mask box (accessory cards use 140%), so
        // clip to the mask bounds before applying the DST_IN mask.
        clipChildren = true
        clipToPadding = true
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (mask == null) requestMask(currentMaskRes)
    }

    fun setMask(maskRes: Int) {
        if (maskRes == currentMaskRes) return
        currentMaskRes = maskRes
        mask = null
        if (isAttachedToWindow) requestMask(maskRes)
        invalidate()
    }

    /** A recycled card may already have switched rarity by the time a cold mask arrives. */
    private fun requestMask(resource: Int) {
        bundledArt.bindTo(this, resource) { bitmap ->
            if (currentMaskRes == resource) {
                mask = bitmap
                invalidate()
            }
        }
    }

    private companion object {
        val platePaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    }

    override fun dispatchDraw(canvas: Canvas) {
        // Do not expose an unmasked sprite while its plate is still loading.
        val currentMask = mask ?: return
        val save = canvas.saveLayer(0f, 0f, width.toFloat(), height.toFloat(), null)
        rect.set(0f, 0f, width.toFloat(), height.toFloat())
        if (drawPlate) canvas.drawBitmap(currentMask, null, rect, platePaint)
        super.dispatchDraw(canvas)
        canvas.drawBitmap(currentMask, null, rect, maskPaint)
        canvas.restoreToCount(save)
    }
}
