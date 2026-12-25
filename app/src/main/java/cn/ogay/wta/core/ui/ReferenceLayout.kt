package cn.ogay.wta.core.ui

import android.content.Context
import android.util.AttributeSet
import android.view.View
import android.widget.FrameLayout
import kotlin.math.roundToInt

/**
 * Places children using the original app's reference coordinate system
 * (for example 120x139 for a collection card) and scales them to the measured
 * width. Small local containers may disable clipping so glow art can extend
 * past the card; page-level viewports never use this layout.
 */
open class ReferenceLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
    private val referenceWidth: Float = 120f,
    private val referenceHeight: Float = 139f,
) : FrameLayout(context, attrs, defStyleAttr) {
    /**
     * Programmatic constructor. The XML constructors above must forward the
     * AttributeSet, otherwise default views lose their android:id and fail
     * ViewBinding's required-view lookup.
     */
    constructor(context: Context, referenceWidth: Float, referenceHeight: Float) :
        this(context, null, 0, referenceWidth, referenceHeight)
    private data class Placement(
        val child: View,
        val x: Float,
        val y: Float,
        val width: Float,
        val height: Float,
    )

    private val placements = ArrayList<Placement>()

    init {
        clipChildren = false
        clipToPadding = false
    }

    fun place(child: View, x: Float, y: Float, width: Float, height: Float) {
        placements.add(Placement(child, x, y, width, height))
        addView(child)
    }

    /**
     * Moves an already placed child, used when a recycled card changes its
     * art scale (for example accessory art uses a larger zoom).
     */
    fun updatePlacement(child: View, x: Float, y: Float, width: Float, height: Float) {
        val index = placements.indexOfFirst { it.child === child }
        if (index < 0) return
        val current = placements[index]
        if (current.x == x && current.y == y && current.width == width && current.height == height) return
        placements[index] = Placement(child, x, y, width, height)
        requestLayout()
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val scale = if (width > 0) width / referenceWidth else 0f
        val desiredHeight = (referenceHeight * scale).roundToInt()
        setMeasuredDimension(width, resolveSize(desiredHeight, heightMeasureSpec))
        for (placement in placements) {
            placement.child.measure(
                MeasureSpec.makeMeasureSpec((placement.width * scale).roundToInt(), MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec((placement.height * scale).roundToInt(), MeasureSpec.EXACTLY),
            )
        }
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        val scale = width / referenceWidth
        for (placement in placements) {
            val child = placement.child
            val childLeft = (placement.x * scale).roundToInt()
            val childTop = (placement.y * scale).roundToInt()
            child.layout(childLeft, childTop, childLeft + child.measuredWidth, childTop + child.measuredHeight)
        }
    }
}
