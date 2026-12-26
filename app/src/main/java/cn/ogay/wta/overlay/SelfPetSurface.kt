package cn.ogay.wta.overlay

import android.content.Context
import android.util.AttributeSet
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout

/** A pass-through pet and its animated emote share a single Android overlay and a single opacity. */
internal class SelfPetSurface @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : FrameLayout(context, attrs, defStyleAttr) {
    val pet = PetView(context)

    init {
        addView(pet, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    /** Space reserved above the artwork is not part of the drag anchor or member avoidance bounds. */
    var headroom: Int
        get() = (pet.layoutParams as LayoutParams).topMargin
        set(value) {
            if (value == headroom) return
            val layout = pet.layoutParams as LayoutParams
            layout.topMargin = value
            pet.layoutParams = layout
        }

    /** FrameLayout does not normally dispatch OUTSIDE to children. Only the opted-in pet handles it. */
    override fun dispatchTouchEvent(event: MotionEvent): Boolean =
        if (event.actionMasked == MotionEvent.ACTION_OUTSIDE) pet.dispatchTouchEvent(event)
        else super.dispatchTouchEvent(event)

    /** Position a floating emote or chest reward bubble in window-local coordinates without moving the system window. */
    fun placeBubble(
        view: View,
        bubble: PetOverlayGeometry.EmoteBubbleWindow,
        window: WindowManager.LayoutParams,
    ) {
        val gravity = Gravity.TOP or Gravity.getAbsoluteGravity(Gravity.START, LAYOUT_DIRECTION_LTR)
        val layout = LayoutParams(bubble.width, bubble.height, gravity).apply {
            leftMargin = bubble.x - window.x
            topMargin = bubble.y - window.y
        }
        if (view.parent == null) addView(view, layout) else view.layoutParams = layout
    }
}
