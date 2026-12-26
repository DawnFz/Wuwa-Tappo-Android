package cn.ogay.wta.feature.bag

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.RectF
import android.util.AttributeSet
import android.widget.LinearLayout
import cn.ogay.wta.core.ui.buildClockwiseRoundedRectPath

/**
 * Rounded-rectangle chest card whose cooldown progress wraps clockwise around
 * its perimeter starting from 12 o'clock (zero allocations in onDraw).
 */
class ChestSlotView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : LinearLayout(context, attrs, defStyleAttr) {
    private val density = context.resources.displayMetrics.density
    private val cornerRadius = 16f * density
    private val strokeReady = 2f * density
    private val strokeTrack = 2.5f * density
    private val strokeProgress = 2.8f * density
    private val strokeMuted = 1.5f * density
    private val inset = strokeProgress * 0.5f

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val progressPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = strokeProgress
        color = COLOR_PROGRESS
    }

    private val drawRect = RectF()
    private val perimeterPath = Path()
    private val progressPath = Path()
    private val pathMeasure = PathMeasure()
    private var pathLength = 0f

    private var ready = false
    private var canOpen = false
    private var opening = false
    private var remainingProgress = 0f

    init {
        setWillNotDraw(false)
    }

    fun bindState(
        ready: Boolean,
        canOpen: Boolean,
        opening: Boolean,
        remainingProgress: Float,
    ) {
        val clamped = remainingProgress.coerceIn(0f, 1f)
        if (this.ready == ready && this.canOpen == canOpen && this.opening == opening &&
            this.remainingProgress == clamped
        ) {
            return
        }
        this.ready = ready
        this.canOpen = canOpen
        this.opening = opening
        this.remainingProgress = clamped
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) {
            pathLength = 0f
            return
        }
        drawRect.set(inset, inset, w - inset, h - inset)
        buildClockwiseRoundedRectPath(perimeterPath, drawRect, (cornerRadius - inset).coerceAtLeast(0f))
        pathMeasure.setPath(perimeterPath, false)
        pathLength = pathMeasure.length
    }

    override fun onDraw(canvas: Canvas) {
        if (pathLength <= 0f) return
        val inCooldown = !ready && remainingProgress > 0f
        when {
            canOpen -> {
                fillPaint.color = COLOR_FILL_READY
                trackPaint.color = COLOR_BORDER_READY
                trackPaint.strokeWidth = strokeReady
                canvas.drawPath(perimeterPath, fillPaint)
                canvas.drawPath(perimeterPath, trackPaint)
            }

            opening -> {
                fillPaint.color = COLOR_FILL_OPENING
                trackPaint.color = COLOR_BORDER_READY
                trackPaint.strokeWidth = strokeReady
                canvas.drawPath(perimeterPath, fillPaint)
                canvas.drawPath(perimeterPath, trackPaint)
            }

            inCooldown -> {
                fillPaint.color = COLOR_FILL_COOLDOWN
                trackPaint.color = COLOR_TRACK_COOLDOWN
                trackPaint.strokeWidth = strokeTrack
                canvas.drawPath(perimeterPath, fillPaint)
                canvas.drawPath(perimeterPath, trackPaint)
                val charged = (1f - remainingProgress).coerceIn(0f, 1f)
                if (charged > 0f) {
                    progressPath.reset()
                    pathMeasure.getSegment(0f, pathLength * charged, progressPath, true)
                    canvas.drawPath(progressPath, progressPaint)
                }
            }

            else -> {
                fillPaint.color = COLOR_FILL_MUTED
                trackPaint.color = COLOR_BORDER_MUTED
                trackPaint.strokeWidth = strokeMuted
                canvas.drawPath(perimeterPath, fillPaint)
                canvas.drawPath(perimeterPath, trackPaint)
            }
        }
    }

    private companion object {
        val COLOR_FILL_READY = Color.rgb(254, 210, 145)
        val COLOR_FILL_OPENING = Color.rgb(246, 215, 166)
        val COLOR_BORDER_READY = Color.rgb(200, 136, 101)
        val COLOR_FILL_COOLDOWN = Color.rgb(255, 248, 236)
        val COLOR_TRACK_COOLDOWN = Color.rgb(235, 216, 190)
        val COLOR_PROGRESS = Color.rgb(217, 147, 82)
        val COLOR_FILL_MUTED = Color.rgb(246, 233, 211)
        val COLOR_BORDER_MUTED = Color.rgb(227, 203, 176)
    }
}
