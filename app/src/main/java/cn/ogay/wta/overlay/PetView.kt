package cn.ogay.wta.overlay

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import androidx.core.graphics.withSave
import cn.ogay.wta.core.model.ChestPlace
import cn.ogay.wta.input.WindowTouches
import cn.ogay.wta.input.isWindowFingerContact
import kotlin.math.hypot

/** A member hand action belongs to its owner's room event, never to a local click. */
internal fun animateLocalPetClick(member: Boolean, finger: Boolean, animatesFingerDown: Boolean): Boolean =
    !member && !(finger && animatesFingerDown)

/**
 * Custom desktop pet view rebuilt from the original PetSpriteView:
 * - 200x213 reference units for both self and room members
 * - 200x200 artwork with optional layered head/body frames for blinking and
 *   hand-tap motion
 * - bottom paper plate with click count + toolbar for the self pet, or the
 *   member name for room pets
 * - no per-frame work while idle; only a short blink tick and a 160ms tap frame
 */
class PetView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {
    interface Listener {
        /** A self pet can already have animated on the global finger down. */
        fun animatesFingerDown(): Boolean = false
        fun onPetTap()
        fun onDragStart(rawX: Float, rawY: Float)
        fun onDragMove(rawX: Float, rawY: Float)
        fun onDragEnd()
        fun onSettingsTap() = Unit
        fun onChestTap(place: ChestPlace) = Unit
    }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val artRect = RectF()
    private val footer = PetFooter(context)
    private val chestBadges = PetChestBadges(context)
    private val frames = object : PetFrames<Bitmap>() {
        override fun schedule(action: Runnable, delayMs: Long) {
            postDelayed(action, delayMs)
        }

        override fun cancel(action: Runnable) {
            removeCallbacks(action)
        }

        override fun redraw() = invalidate()
    }

    private var memberMode = false
    private var artwork: PetArtwork? = null
    private var nameText = ""
    private var clickText = "—"
    private var statusText = ""
    private var error = false
    private var listener: Listener? = null

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var downRawX = 0f
    private var downRawY = 0f
    private var dragging = false
    private var fingerClick = false
    internal var windowTouches: WindowTouches? = null
        set(value) {
            if (field === value) return
            field?.setWatching(false)
            field = value
            updateContactAvailability()
        }

    init {
        isClickable = true
        isFocusable = true
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
    }

    fun setListener(listener: Listener?) {
        this.listener = listener
    }

    fun setMemberMode(member: Boolean) {
        if (memberMode == member) return
        memberMode = member
        updateContactAvailability()
        if (isAttachedToWindow) {
            footer.attach(this, member)
            updateCaption()
        }
    }

    fun setLabel(text: String) {
        if (nameText == text) return
        nameText = text
        if (memberMode) updateCaption()
    }

    fun setClickText(text: String) {
        if (clickText == text) return
        clickText = text
        if (!memberMode) updateCaption()
    }

    internal fun setChestSlots(left: PetChestSlotUi?, right: PetChestSlotUi?) {
        val changed = if (memberMode) chestBadges.clear() else chestBadges.update(left, right)
        if (changed) invalidate()
    }

    /** Avoid laying out the default self caption before a member's mode has been selected. */
    private fun updateCaption() {
        if (isAttachedToWindow && footer.update(memberMode, nameText, clickText)) invalidate()
    }

    fun setStatus(text: String, isError: Boolean = false) {
        if (statusText == text && error == isError) return
        statusText = text
        error = isError
        if (artwork == null) invalidate()
    }

    fun setSprites(value: PetArtwork?) {
        val replaced = artwork !== value
        val clearStatus = artwork == null && statusText.isNotEmpty()
        statusText = ""
        error = false
        if (replaced) {
            artwork = value
            val layers = value?.takeIf { it.animated }
            frames.bind(layers?.heads.orEmpty(), layers?.bodies.orEmpty())
        }
        if (replaced || clearStatus) invalidate()
    }

    fun clearSprites() {
        setSprites(null)
    }

    /** A loaded self pet without an alternate hand still reacts to a touch. */
    fun tap() = frames.tap(pressFallback = !memberMode && artwork != null)

    fun animate(enabled: Boolean) = frames.enable(enabled && isAttachedToWindow)

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        footer.attach(this, memberMode)
        updateCaption()
        animate(true)
        updateContactAvailability()
    }

    /** A successful addView request alone does not mean this window is actually attached and visible. */
    private fun updateContactAvailability() {
        windowTouches?.setWatching(!memberMode && isAttachedToWindow && windowVisibility == VISIBLE && isShown)
    }

    /** The window can disappear independently of our preference, for example while switching apps. */
    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        updateContactAvailability()
    }

    override fun onDetachedFromWindow() {
        windowTouches?.setWatching(false)
        animate(false)
        footer.detach()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val factor = width / PetOverlayGeometry.ART_SIZE
        canvas.withSave {
            scale(factor, factor)
            footer.draw(this, paint, memberMode)
            val current = artwork
            if (current != null) {
                // Only the artwork compresses, anchored at the feet. The footer and hit area stay put.
                if (frames.pressed) scale(1f, 0.96f, 100f, 200f)
                drawArtwork(this, current)
            } else if (statusText.isNotEmpty()) {
                footer.drawStatus(this, statusText)
            }
            if (!memberMode) chestBadges.draw(this)
        }
    }

    /** Preserve the head, body and accessory order and the character-relative accessory offsets. */
    private fun drawArtwork(canvas: Canvas, current: PetArtwork) {
        if (current.animated) {
            drawSprite(canvas, frames.head)
            drawSprite(canvas, frames.body)
        } else {
            drawSprite(canvas, current.full)
        }
        val accessory = current.accessory ?: return
        artRect.set(
            current.accessoryOffsetX,
            current.accessoryOffsetY,
            200f + current.accessoryOffsetX,
            200f + current.accessoryOffsetY,
        )
        canvas.drawBitmap(accessory, null, artRect, paint)
    }

    private fun drawSprite(canvas: Canvas, bitmap: Bitmap?) {
        if (bitmap == null) return
        artRect.set(0f, 0f, 200f, 200f)
        canvas.drawBitmap(bitmap, null, artRect, paint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val target = windowTouches
        if (target != null && !memberMode && event.pointerCount > 0 &&
            isWindowFingerContact(event.actionMasked, event.source, event.getToolType(0), event.deviceId)
        ) target.down()
        when (event.actionMasked) {
            MotionEvent.ACTION_OUTSIDE -> return false
            MotionEvent.ACTION_DOWN -> {
                downRawX = event.rawX
                downRawY = event.rawY
                dragging = false
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (!dragging) {
                    val distance = hypot(event.rawX - downRawX, event.rawY - downRawY)
                    if (distance > touchSlop) {
                        dragging = true
                        listener?.onDragStart(downRawX, downRawY)
                        listener?.onDragMove(event.rawX, event.rawY)
                    }
                } else {
                    listener?.onDragMove(event.rawX, event.rawY)
                }
                return true
            }

            MotionEvent.ACTION_UP -> {
                if (dragging) {
                    dragging = false
                    listener?.onDragEnd()
                } else {
                    val chest = if (!memberMode) chestBadges.hitTest(event.x, event.y, width) else null
                    when {
                        chest != null -> listener?.onChestTap(chest)
                        isSettingsHit(event.x, event.y) -> listener?.onSettingsTap()
                        else -> {
                            fingerClick = event.isFromSource(InputDevice.SOURCE_TOUCHSCREEN) &&
                                event.getToolType(0) == MotionEvent.TOOL_TYPE_FINGER
                            try {
                                performClick()
                            } finally {
                                fingerClick = false
                            }
                        }
                    }
                }
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                if (dragging) {
                    dragging = false
                    listener?.onDragEnd()
                }
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        // Accessibility and mouse clicks do not produce a global finger contact.
        if (animateLocalPetClick(memberMode, fingerClick, listener?.animatesFingerDown() == true)) tap()
        listener?.onPetTap()
        return true
    }

    private fun isSettingsHit(x: Float, y: Float): Boolean {
        if (memberMode || width <= 0) return false
        val scale = width / PetOverlayGeometry.ART_SIZE
        return x >= 162f * scale && x <= 200f * scale &&
            y >= 179f * scale && y <= 211f * scale
    }
}
