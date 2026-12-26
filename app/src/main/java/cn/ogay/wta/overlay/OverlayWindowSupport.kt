package cn.ogay.wta.overlay

import android.graphics.PixelFormat
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager

/** Shared overlay-window math and flags used by both window owners. */
object OverlayWindowSupport {
    const val TITLE_PET = "WtaPet"
    const val TITLE_MENU = "WtaPetMenu"
    const val TITLE_BUBBLE = "WtaPetBubble"
    const val TITLE_CHEST_REWARD = "WtaPetChestReward"
    const val TITLE_ROOM_PET_PREFIX = "WtaRoomPet"
    const val TITLE_ROOM_BUBBLE_PREFIX = "WtaRoomPetBubble"

    /** Insets are measured once in the full display coordinates used by all overlay windows. */
    fun usableArea(windowManager: WindowManager, density: Float, sizePercent: Int): PetOverlayGeometry.PixelArea {
        val metrics = windowManager.currentWindowMetrics
        val bounds = metrics.bounds
        val windowInsets = metrics.windowInsets
        val insets = windowInsets.getInsetsIgnoringVisibility(
            WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout(),
        )
        return PetOverlayGeometry.usableArea(
            screenLeft = bounds.left,
            screenTop = bounds.top,
            screenRight = bounds.right,
            screenBottom = bounds.bottom,
            insetLeft = insets.left,
            insetTop = insets.top,
            insetRight = insets.right,
            insetBottom = insets.bottom,
            density = density,
            sizePercent = sizePercent,
            cutoutTop = windowInsets.getInsetsIgnoringVisibility(WindowInsets.Type.displayCutout()).top,
        )
    }

    /** Mutate the platform parameters only when the gesture reaches a new pixel. */
    internal fun move(
        params: WindowManager.LayoutParams, drag: PetDrag, rawX: Float, rawY: Float, area: PetOverlayGeometry.PixelArea,
    ): Boolean {
        if (!drag.move(rawX, rawY, area, params.width, params.height)) return false
        params.x = drag.x
        params.y = drag.y
        return true
    }

    fun windowFlags(touchable: Boolean, watchOutside: Boolean = false): Int {
        var flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        if (!touchable) {
            flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        }
        if (watchOutside) {
            flags = flags or WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
        }
        return flags
    }

    fun overlayParams(
        size: PetOverlayGeometry.PixelSize,
        touchable: Boolean,
        alpha: Float,
        title: String,
        watchOutside: Boolean = false,
    ): WindowManager.LayoutParams = WindowManager.LayoutParams(
        size.width,
        size.height,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        windowFlags(touchable, watchOutside),
        PixelFormat.TRANSLUCENT,
    ).apply {
        // The geometry already avoids system bars and cutouts; do not shift its origin a second time.
        fitInsetsTypes = 0
        layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        // Drag deltas and saved x fractions use a physical left origin in both LTR and RTL layouts.
        gravity = Gravity.TOP or Gravity.getAbsoluteGravity(Gravity.START, View.LAYOUT_DIRECTION_LTR)
        this.alpha = alpha
        softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_UNSPECIFIED
        setTitle(title)
    }
}
