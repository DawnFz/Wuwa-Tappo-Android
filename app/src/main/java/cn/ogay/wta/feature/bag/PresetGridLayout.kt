package cn.ogay.wta.feature.bag

import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.ScrollView
import androidx.core.view.isGone
import kotlin.math.abs
import kotlin.math.roundToInt

/** A bounded vertical viewport inside the bag header; the bag itself remains one RecyclerView. */
class PresetGridLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = android.R.attr.scrollViewStyle,
) : ScrollView(context, attrs, defStyleAttr) {
    private val rows = PresetRows(context)
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private var lastY = 0f

    init {
        addView(rows, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
    }

    /** Keep a single content child and reuse every plate created by the header. */
    internal fun addPlate(plate: PresetIconView) = rows.addView(plate)

    /** Measure the entire content, then bound only the scrolling viewport. */
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        setMeasuredDimension(measuredWidthAndState, resolveSize(rows.grid.viewportHeight, heightMeasureSpec))
    }

    /** Give the inner list first refusal, then release an outward drag to the bag at either edge. */
    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        val handled = super.dispatchTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastY = event.y
                val scrollable = canScrollVertically(-1) || canScrollVertically(1)
                parent?.requestDisallowInterceptTouchEvent(handled && scrollable)
            }
            MotionEvent.ACTION_MOVE -> {
                val dy = lastY - event.y
                if (abs(dy) > slop) {
                    lastY = event.y
                    parent?.requestDisallowInterceptTouchEvent(handled && canScrollVertically(dy.toInt()))
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> parent?.requestDisallowInterceptTouchEvent(false)
        }
        return handled
    }
}

/** Place only currently visible slots; pooled hidden add buttons do not extend the scroll range. */
private class PresetRows(context: Context) : ViewGroup(context) {
    val grid = PresetGridGeometry(
        gap = (resources.displayMetrics.density * 6).roundToInt(),
        maxSide = (resources.displayMetrics.density * 56).roundToInt(),
    )

    /** Size plates against the actual available panel width, including split screen. */
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        var count = 0
        forEachPlate { count++ }
        grid.measure(width, count)
        val spec = MeasureSpec.makeMeasureSpec(grid.side, MeasureSpec.EXACTLY)
        forEachPlate { it.measure(spec, spec) }
        setMeasuredDimension(width, resolveSize(grid.contentHeight, heightMeasureSpec))
    }

    /** Keep ordinal positions stable when reversing the reading direction. */
    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        val rtl = layoutDirection == LAYOUT_DIRECTION_RTL
        var slot = 0
        forEachPlate { plate ->
            val x = grid.left(slot, rtl)
            val y = grid.top(slot)
            plate.layout(x, y, x + grid.side, y + grid.side)
            slot++
        }
    }

    /** Hidden pooled plates must participate in neither measurement nor placement. */
    private inline fun forEachPlate(block: (View) -> Unit) {
        for (index in 0 until childCount) {
            val plate = getChildAt(index)
            if (!plate.isGone) block(plate)
        }
    }
}
