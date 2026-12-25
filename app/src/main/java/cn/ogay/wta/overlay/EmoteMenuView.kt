package cn.ogay.wta.overlay

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import android.view.animation.LinearInterpolator
import android.view.animation.PathInterpolator
import androidx.core.graphics.withSave
import androidx.core.graphics.withTranslation
import cn.ogay.wta.R
import cn.ogay.wta.core.ui.bindWindowArt
import cn.ogay.wta.core.ui.bundledArt
import kotlinx.coroutines.Job
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Fan-shaped emotes menu from Wuwa Tappo. The window uses the original
 * 120x213 reference coordinate system and scales with the pet. Buttons pop out
 * along an arc on the pet's left side; closing plays the same timeline in
 * reverse. The menu never dismisses itself on outside touches or on selecting
 * an emote: only tapping the pet toggles it closed, matching the official PC
 * behavior.
 */
class EmoteMenuView(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val plate = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFDF9ED.toInt()
        setShadowLayer(2f, 0f, 2f, 0x33000000)
    }
    private var artJob: Job? = null
    private var back: Bitmap? = null
    private var edge: Bitmap? = null
    private val ease = PathInterpolator(0.34f, 1.45f, 0.48f, 1.0f)
    private val imageRect = RectF()

    private var ids: List<Int> = emptyList()
    private var bitmaps: List<Bitmap?> = emptyList()
    private var onSelect: ((Int) -> Unit)? = null
    private var onClosed: (() -> Unit)? = null
    private var pressed = -1
    private val presses = Array(MAX_ITEMS) { EmotePress() }
    private val pressAnimators = arrayOfNulls<ValueAnimator>(MAX_ITEMS)
    private var elapsed = 0f
    private var closing = false
    private var animator: ValueAnimator? = null

    init {
        isClickable = true
        contentDescription = "已装备表情，点击发送；再次点击自己的桌宠关闭"
    }

    fun bind(
        ids: List<Int>,
        bitmaps: List<Bitmap?>,
        onSelect: (Int) -> Unit,
    ) {
        require(ids.size == bitmaps.size) { "emote ids and bitmaps must line up" }
        val shown = ids.take(MAX_ITEMS)
        if (this.ids != shown) resetPresses()
        this.ids = shown
        this.bitmaps = bitmaps.take(MAX_ITEMS)
        this.onSelect = onSelect
        invalidate()
    }

    fun clear() {
        cancelAnimation()
        ids = emptyList()
        bitmaps = emptyList()
        onSelect = null
        onClosed = null
        closing = false
        elapsed = 0f
    }

    /** Plays the unfold animation backwards and reports once the view can be removed. */
    fun close(onClosed: () -> Unit) {
        if (closing) return
        closing = true
        this.onClosed = onClosed
        cancelAnimation()
        val start = elapsed.coerceAtLeast(1f)
        val reverse = ValueAnimator.ofFloat(start, 0f).apply {
            duration = start.toLong().coerceAtLeast(1L)
            interpolator = LinearInterpolator()
            addUpdateListener {
                elapsed = it.animatedValue as Float
                invalidate()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (animator !== animation) return
                    animator = null
                    elapsed = 0f
                    closing = false
                    invalidate()
                    val callback = this@EmoteMenuView.onClosed
                    this@EmoteMenuView.onClosed = null
                    callback?.invoke()
                }
            })
        }
        animator = reverse
        reverse.start()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        cancelAnimation()
        if (closing) return
        artJob = bindWindowArt({ source ->
            bundledArt.load(source, R.drawable.ui_emotion_button_back) to
                bundledArt.load(source, R.drawable.ui_emotion_button_edge)
        }) { (background, rim) ->
            back = background
            edge = rim
        }
        elapsed = 0f
        animator = ValueAnimator.ofFloat(0f, 720f).apply {
            duration = 720L
            interpolator = LinearInterpolator()
            addUpdateListener {
                elapsed = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    override fun onDetachedFromWindow() {
        cancelAnimation()
        artJob?.cancel()
        artJob = null
        back = null
        edge = null
        super.onDetachedFromWindow()
    }

    /** Keep one animator per used slot so a new selection does not cut a neighbour's rebound short. */
    private fun animatePress(index: Int, action: EmotePress.Action) {
        val press = presses[index]
        val motion = pressAnimators[index] ?: ValueAnimator.ofFloat(0f, 1f).apply {
            interpolator = LinearInterpolator()
            addUpdateListener {
                press.update(it.animatedFraction)
                invalidate()
            }
            pressAnimators[index] = this
        }
        motion.cancel()
        motion.duration = press.begin(action)
        motion.start()
    }

    /** A slide off or cancellation must not finish a selection pulse. */
    private fun releasePress(selected: Boolean) {
        if (pressed < 0) return
        animatePress(pressed, if (selected) EmotePress.Action.SELECT else EmotePress.Action.CANCEL)
        pressed = -1
    }

    /** Cancel transient item feedback before a menu is replaced, closed or detached. */
    private fun resetPresses() {
        pressed = -1
        for (index in presses.indices) {
            pressAnimators[index]?.cancel()
            presses[index].reset()
        }
    }

    private fun cancelAnimation() {
        resetPresses()
        val running = animator
        animator = null
        running?.cancel()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val factor = width / PetOverlayGeometry.MENU_REFERENCE_WIDTH
        canvas.withSave {
            scale(factor, factor)
            for (index in ids.indices) drawButton(this, index)
        }
    }

    /** The animator alone schedules frames, so a completed or cancelled menu stays idle. */
    private fun drawButton(canvas: Canvas, index: Int) {
        val progress = ((elapsed - index * 45f) / 520f).coerceIn(0f, 1f)
        val amount = ease.getInterpolation(progress)
        val x = POSITION_X[index] + (1f - amount) * 8f
        val y = 181f + (POSITION_Y[index] - 181f) * amount
        canvas.withTranslation(x, y) {
            rotate((-70f - index * 25f) * (1f - amount))
            val shown = (0.15f + 0.85f * amount) * presses[index].scale
            scale(shown, shown)
            plate.alpha = (128 * amount).roundToInt().coerceIn(0, 255)
            drawCircle(0f, 0f, 17f, plate)
            paint.alpha = (255 * amount).roundToInt().coerceIn(0, 255)
            drawLayer(this, back, 17f)
            drawLayer(this, bitmaps[index], 15f)
            drawLayer(this, edge, 17f)
        }
    }

    /** Draw a centered layer with the shared destination rectangle. */
    private fun drawLayer(canvas: Canvas, image: Bitmap?, radius: Float) {
        if (image == null) return
        imageRect.set(-radius, -radius, radius, radius)
        canvas.drawBitmap(image, null, imageRect, paint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (closing) return true
        when (event.actionMasked) {
            MotionEvent.ACTION_OUTSIDE -> return true

            MotionEvent.ACTION_DOWN -> {
                releasePress(selected = false)
                pressed = hit(event.x, event.y)
                if (pressed >= 0) animatePress(pressed, EmotePress.Action.DOWN)
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (pressed >= 0 && hit(event.x, event.y) != pressed) {
                    releasePress(selected = false)
                }
                return true
            }

            MotionEvent.ACTION_UP -> {
                val down = pressed
                val selected = down >= 0 && down == hit(event.x, event.y)
                releasePress(selected)
                if (selected) {
                    performClick()
                    ids.getOrNull(down)?.let { onSelect?.invoke(it) }
                }
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                releasePress(selected = false)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    private fun hit(x: Float, y: Float): Int {
        if (elapsed < 500f || width <= 0) return -1
        val scale = width / PetOverlayGeometry.MENU_REFERENCE_WIDTH
        val refX = x / scale
        val refY = y / scale
        var best = -1
        var bestDistance = Float.MAX_VALUE
        val count = ids.size.coerceAtMost(MAX_ITEMS)
        for (index in 0 until count) {
            val distance = hypot(refX - POSITION_X[index], refY - POSITION_Y[index])
            if (distance < bestDistance) {
                bestDistance = distance
                best = index
            }
        }
        return if (bestDistance <= 24f) best else -1
    }

    private companion object {
        const val MAX_ITEMS = 5
        val POSITION_X = floatArrayOf(24f, 18f, 24f, 42f, 70f)
        val POSITION_Y = floatArrayOf(164f, 128f, 92f, 61f, 42f)
    }
}
