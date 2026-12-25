package cn.ogay.wta.core.ui

import android.content.Context
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Matrix
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import androidx.core.content.ContextCompat
import androidx.core.graphics.withClip
import cn.ogay.wta.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * The signature Wuwa Tappo paper sheet: a cream tile texture, striped wave
 * trim at the top, rounded 30dp corners and a 3dp inset border. Drawing reuses
 * the path, rectangle and paints; the fixed textures are shared across activities.
 */
class PaperBackgroundDrawable(context: Context, scope: CoroutineScope) : Drawable() {
    private val density = context.resources.displayMetrics.density
    private val sheetColor = ContextCompat.getColor(context, R.color.wuwa_paper)
    private val edgeColor = ContextCompat.getColor(context, R.color.wuwa_surface_deep)

    private val texturePaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val trimPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = edgeColor
        style = Paint.Style.STROKE
        strokeWidth = dp(3f)
    }
    private val path = Path()
    private val border = RectF()
    private val trimBounds = RectF()
    private val radius = dp(30f)

    init {
        // A cold start can draw the cream sheet and border immediately, without blocking on PNGs.
        val source = context.applicationContext.resources
        scope.launch {
            bundledArt.load(source, R.drawable.ui_paper)?.let { paper ->
                texturePaint.shader = BitmapShader(paper, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT).apply {
                    setLocalMatrix(Matrix().apply { setScale(density, density) })
                }
            }
            bundledArt.load(source, R.drawable.ui_paper_top)?.let { trim ->
                trimPaint.shader = BitmapShader(trim, Shader.TileMode.REPEAT, Shader.TileMode.CLAMP).apply {
                    setLocalMatrix(Matrix().apply { setScale(dp(120f) / trim.width, dp(28f) / trim.height) })
                }
            }
            invalidateSelf()
        }
    }

    /** The tile paints may arrive later, but their destination only changes with the sheet bounds. */
    override fun onBoundsChange(bounds: android.graphics.Rect) {
        super.onBoundsChange(bounds)
        border.set(bounds)
        path.reset()
        path.addRoundRect(border, radius, radius, Path.Direction.CW)
        trimBounds.set(border)
        trimBounds.bottom = border.top + dp(28f)
        border.inset(dp(1.5f), dp(1.5f))
    }

    override fun draw(canvas: Canvas) {
        val bounds = bounds
        if (bounds.isEmpty) return
        canvas.withClip(path) {
            drawColor(sheetColor)
            if (texturePaint.shader != null) drawRect(bounds, texturePaint)
            if (trimPaint.shader != null) drawRect(trimBounds, trimPaint)
            drawRoundRect(border, radius, radius, borderPaint)
        }
    }

    override fun getOutline(outline: Outline) {
        outline.setRoundRect(bounds, radius)
        outline.alpha = 1f
    }

    override fun setAlpha(alpha: Int) = Unit
    override fun setColorFilter(colorFilter: ColorFilter?) = Unit

    @Deprecated("Deprecated in Drawable")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

    private fun dp(value: Float): Float = value * density
}
