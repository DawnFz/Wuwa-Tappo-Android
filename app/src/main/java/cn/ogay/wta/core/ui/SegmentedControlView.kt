package cn.ogay.wta.core.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.text.TextUtils
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.content.res.ResourcesCompat
import cn.ogay.wta.R
import kotlin.math.roundToInt

/**
 * Shared segmented control used by the login, bag, atlas, synthesis and
 * material-picker pages. Styled after the official PC tab bar: a paper track,
 * a raised gold pill that overhangs the track by 2dp with a gold drop shadow,
 * and 15/13/12sp labels that turn bold when selected.
 *
 * Every tab owns an equal, full-width slot with the full control height as its
 * touch target, and the selected pill spans its slot (minus a small 2dp inset)
 * so both the hit area and the capsule stay comfortably wide.
 */
class SegmentedControlView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : ViewGroup(context, attrs, defStyleAttr) {
    private val density = resources.displayMetrics.density
    private val medium = ResourcesCompat.getFont(context, R.font.wuwa_medium)
    private val bold = ResourcesCompat.getFont(context, R.font.wuwa_bold)
    private val activeColor = ContextCompat.getColor(context, R.color.wuwa_text_primary)
    private val inactiveColor = ContextCompat.getColor(context, R.color.wuwa_text_secondary)
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = ContextCompat.getColor(context, R.color.wuwa_surface_deep)
    }
    private val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = ContextCompat.getColor(context, R.color.wuwa_button)
    }
    private val edgeFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = ContextCompat.getColor(context, R.color.wuwa_button_edge)
    }
    private val edgeStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = ContextCompat.getColor(context, R.color.wuwa_button_edge)
        strokeWidth = dp(1f).toFloat()
    }
    private val trackRect = RectF()
    private val shadowRect = RectF()
    private val pillRect = RectF()
    private val strokeRect = RectF()
    private val tabs = ArrayList<TextView>()
    private var labels: List<String> = emptyList()
    private var selected = 0
    private var onSelected: ((Int) -> Unit)? = null
    private val emptyItems = FloatArray(0)
    private var itemLefts = emptyItems
    private var itemWidths = emptyItems
    private var pillLeft = 0f
    private var pillRight = 0f

    init {
        setWillNotDraw(false)
        isClickable = true
        minimumHeight = dp(44f)
    }

    fun setItems(
        newLabels: List<String>,
        selectedIndex: Int = 0,
        onSelected: ((Int) -> Unit)? = null,
    ) {
        this.onSelected = onSelected
        if (labels == newLabels && tabs.size == newLabels.size) {
            select(selectedIndex)
            return
        }
        labels = newLabels
        selected = selectedIndex.coerceIn(0, (newLabels.size - 1).coerceAtLeast(0))
        removeAllViews()
        tabs.clear()
        val textSize = when {
            newLabels.size > 4 -> 12f
            newLabels.size > 3 -> 13f
            else -> 15f
        }
        newLabels.forEachIndexed { index, label ->
            val tab = TextView(context).apply {
                text = label
                gravity = Gravity.CENTER
                setTextSize(TypedValue.COMPLEX_UNIT_SP, textSize)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                includeFontPadding = false
                isSingleLine = true
                isFocusable = true
                isEnabled = this@SegmentedControlView.isEnabled
                setOnClickListener {
                    if (this@SegmentedControlView.isEnabled) selectFromUser(index)
                }
            }
            tabs.add(tab)
            addView(tab)
        }
        val count = tabs.size
        itemLefts = FloatArray(count)
        itemWidths = FloatArray(count)
        updateTabs()
    }

    fun select(index: Int) {
        val safe = index.coerceIn(0, (labels.size - 1).coerceAtLeast(0))
        if (safe == selected) {
            updateTabs()
            return
        }
        selected = safe
        updateTabs()
    }

    override fun setEnabled(enabled: Boolean) {
        super.setEnabled(enabled)
        alpha = if (enabled) 1f else 0.45f
        tabs.forEach { it.isEnabled = enabled }
    }

    private fun selectFromUser(index: Int) {
        if (index == selected) return
        selected = index.coerceIn(0, (labels.size - 1).coerceAtLeast(0))
        updateTabs()
        this.onSelected?.invoke(selected)
    }

    private fun updateTabs() {
        tabs.forEachIndexed { index, tab ->
            val active = index == selected
            tab.setTextColor(if (active) activeColor else inactiveColor)
            tab.typeface = if (active) bold else medium
            tab.isSelected = active
            tab.isEnabled = isEnabled
        }
        requestLayout()
        invalidate()
    }

    override fun generateDefaultLayoutParams(): LayoutParams =
        LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val widthMode = MeasureSpec.getMode(widthMeasureSpec)
        val widthSize = MeasureSpec.getSize(widthMeasureSpec)
        val heightMode = MeasureSpec.getMode(heightMeasureSpec)
        val heightSize = MeasureSpec.getSize(heightMeasureSpec)
        val desiredHeight = dp(44f)
        val measuredHeight = when (heightMode) {
            MeasureSpec.EXACTLY -> heightSize
            MeasureSpec.AT_MOST -> minOf(desiredHeight, heightSize)
            else -> desiredHeight
        }
        val count = tabs.size
        if (count == 0) {
            itemLefts = emptyItems
            itemWidths = emptyItems
            pillLeft = 0f
            pillRight = 0f
            setMeasuredDimension(
                if (widthMode == MeasureSpec.UNSPECIFIED) 0 else resolveSize(widthSize, widthMeasureSpec),
                measuredHeight,
            )
            return
        }
        val unspecified = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        var desiredContent = 0f
        val horizontalPadding = dp(14f).toFloat()
        for (tab in tabs) {
            tab.measure(unspecified, unspecified)
            desiredContent += tab.measuredWidth.toFloat() + horizontalPadding * 2f
        }
        val available = when (widthMode) {
            MeasureSpec.UNSPECIFIED -> desiredContent
            else -> (widthSize - paddingLeft - paddingRight).coerceAtLeast(1).toFloat()
        }
        // Equal slots divide the full track width so every label gets a wide,
        // contiguous touch target and the active capsule fills its whole slot.
        val slot = available / count
        for (index in 0 until count) {
            itemLefts[index] = paddingLeft + slot * index
            itemWidths[index] = slot
        }
        val contentHeight = (measuredHeight - dp(2f)).coerceAtLeast(1)
        val childWidth = slot.roundToInt().coerceAtLeast(1)
        val childHeightSpec = MeasureSpec.makeMeasureSpec(contentHeight, MeasureSpec.EXACTLY)
        for (index in 0 until count) {
            tabs[index].measure(
                MeasureSpec.makeMeasureSpec(childWidth, MeasureSpec.EXACTLY),
                childHeightSpec,
            )
        }
        val active = selected.coerceIn(0, count - 1)
        val pillInset = dp(2f).toFloat().coerceAtMost(slot / 4f)
        pillLeft = itemLefts[active] + pillInset
        pillRight = itemLefts[active] + itemWidths[active] - pillInset
        val measuredWidth = if (widthMode == MeasureSpec.UNSPECIFIED) {
            desiredContent.roundToInt() + paddingLeft + paddingRight
        } else {
            resolveSize(widthSize, widthMeasureSpec)
        }
        setMeasuredDimension(measuredWidth, measuredHeight)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val contentHeight = (height - dp(2f)).coerceAtLeast(1)
        for (index in 0 until tabs.size) {
            val child = tabs[index]
            if (index >= itemLefts.size || index >= itemWidths.size) continue
            val left = itemLefts[index].roundToInt()
            val width = itemWidths[index].roundToInt()
            child.layout(left, 0, left + width, contentHeight)
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width <= 0 || height <= 0 || tabs.isEmpty()) return
        val shadowOffset = dp(2f).toFloat()
        val trackInset = dp(2f).toFloat()
        val pillBottom = (height.toFloat() - shadowOffset).coerceAtLeast(1f)
        val trackTop = minOf(trackInset, pillBottom / 4f)
        val trackBottom = (pillBottom - trackInset).coerceAtLeast(trackTop + 1f)
        trackRect.set(paddingLeft.toFloat(), trackTop, (width - paddingRight).toFloat(), trackBottom)
        val trackRadius = trackRect.height() / 2f
        canvas.drawRoundRect(trackRect, trackRadius, trackRadius, trackPaint)
        if (pillRight > pillLeft) {
            shadowRect.set(pillLeft, shadowOffset, pillRight, height.toFloat())
            val shadowRadius = shadowRect.height() / 2f
            canvas.drawRoundRect(shadowRect, shadowRadius, shadowRadius, edgeFillPaint)
            pillRect.set(pillLeft, 0f, pillRight, pillBottom)
            val pillRadius = pillBottom / 2f
            canvas.drawRoundRect(pillRect, pillRadius, pillRadius, pillPaint)
            val inset = edgeStrokePaint.strokeWidth / 2f
            strokeRect.set(
                pillRect.left + inset,
                pillRect.top + inset,
                pillRect.right - inset,
                pillRect.bottom - inset,
            )
            val strokeRadius = (pillRadius - inset).coerceAtLeast(0f)
            canvas.drawRoundRect(strokeRect, strokeRadius, strokeRadius, edgeStrokePaint)
        }
    }

    private fun dp(value: Float): Int = (value * density + 0.5f).toInt()
}
