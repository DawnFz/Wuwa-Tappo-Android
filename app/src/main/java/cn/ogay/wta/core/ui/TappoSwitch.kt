package cn.ogay.wta.core.ui

import android.animation.ArgbEvaluator
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.util.AttributeSet
import android.view.accessibility.AccessibilityNodeInfo
import android.view.animation.AccelerateDecelerateInterpolator
import android.widget.CompoundButton
import androidx.core.content.ContextCompat
import cn.ogay.wta.R

/**
 * Hand-drawn paper switch from Wuwa Tappo: a 44x22dp track with a raised
 * edge, a cream knob and a short 300ms slide. It does not allocate in onDraw.
 */
class TappoSwitch @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : CompoundButton(context, attrs, defStyleAttr) {
    private val density = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private val evaluator = ArgbEvaluator()
    private val offFill = ContextCompat.getColor(context, R.color.wuwa_button)
    private val offEdge = ContextCompat.getColor(context, R.color.wuwa_button_edge)
    private val onFill = ContextCompat.getColor(context, R.color.wuwa_switch_on)
    private val onEdge = ContextCompat.getColor(context, R.color.wuwa_rail)
    private val knob = ContextCompat.getColor(context, R.color.wuwa_switch_knob)
    private var position = 0f
    private var motion: ValueAnimator? = null

    init {
        setButtonDrawable(null as Drawable?)
        background = null
        minimumWidth = dp(56f)
        minimumHeight = dp(48f)
        isClickable = true
        isFocusable = true
        setPadding(0, 0, 0, 0)
    }

    override fun setChecked(checked: Boolean) {
        val changed = checked != isChecked
        super.setChecked(checked)
        if (!changed) return
        val target = if (checked) 1f else 0f
        motion?.cancel()
        if (isLaidOut && isAttachedToWindow) {
            motion = ValueAnimator.ofFloat(position, target).apply {
                duration = 300L
                interpolator = AccelerateDecelerateInterpolator()
                addUpdateListener {
                    position = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
        } else {
            position = target
            invalidate()
        }
    }

    private fun blend(from: Int, to: Int): Int =
        evaluator.evaluate(position, from, to) as Int

    override fun onDraw(canvas: Canvas) {
        canvas.saveLayerAlpha(0f, 0f, width.toFloat(), height.toFloat(), if (isEnabled) 255 else 108)
        canvas.translate((width - 44f * density) / 2f, (height - 24f * density) / 2f)
        canvas.scale(density, density)
        paint.color = blend(offEdge, onEdge)
        rect.set(0f, 2f, 44f, 24f)
        canvas.drawRoundRect(rect, 11f, 11f, paint)
        rect.set(0f, 0f, 44f, 22f)
        canvas.drawRoundRect(rect, 11f, 11f, paint)
        paint.color = blend(offFill, onFill)
        rect.set(2f, 2f, 42f, 20f)
        canvas.drawRoundRect(rect, 9f, 9f, paint)
        paint.color = knob
        canvas.drawCircle(position * 22f + 11f, 11f, 7f, paint)
        canvas.restore()
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.className = "android.widget.Switch"
    }

    override fun onDetachedFromWindow() {
        motion?.cancel()
        motion = null
        position = if (isChecked) 1f else 0f
        super.onDetachedFromWindow()
    }

    private fun dp(value: Float): Int = (value * density + 0.5f).toInt()
}
