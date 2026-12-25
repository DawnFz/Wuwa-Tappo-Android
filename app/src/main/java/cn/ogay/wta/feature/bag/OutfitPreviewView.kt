package cn.ogay.wta.feature.bag

import android.content.ClipData
import android.content.Context
import android.graphics.Bitmap
import android.util.AttributeSet
import android.util.TypedValue
import android.view.DragEvent
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import androidx.core.view.ViewCompat
import cn.ogay.wta.R
import cn.ogay.wta.core.data.AppearanceRules
import cn.ogay.wta.core.model.Artwork
import cn.ogay.wta.core.model.UserProfile
import cn.ogay.wta.core.ui.MaskedLayout
import cn.ogay.wta.core.ui.ReferenceLayout

/** Owns the two sprites so placement always goes through the mask that added them. */
internal class PreviewArtwork(context: Context, side: Float, maskRes: Int) {
    val mask = MaskedLayout(context, side, side, maskRes)
    val character = newLayer()
    val accessory = newLayer()

    /** Keep both sprites decorative; the parent supplies the outfit description. */
    private fun newLayer() = ImageView(mask.context).apply {
        scaleType = ImageView.ScaleType.FIT_CENTER
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        mask.place(this, 0f, 0f, 0f, 0f)
    }

    /** Move existing children without reparenting or clipping against the outer stage. */
    fun align(layers: PreviewGeometry.Layers) {
        mask.updatePlacement(character, layers.left, layers.top, layers.size, layers.size)
        mask.updatePlacement(accessory, layers.accessoryLeft, layers.accessoryTop, layers.size, layers.size)
    }
}

/**
 * The bag header's outfit stage, rebuilt from the original reference layout:
 * a 320x260 stage with the circular preview base, the masked character and
 * accessory, and the five fan-shaped emote slots on the left.
 */
class OutfitPreviewView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : ReferenceLayout(context, attrs, defStyleAttr, 320f, 260f) {
    private val art = PreviewArtwork(context, 300f, R.drawable.ui_preview_mask)
    private val buttons = ArrayList<ReferenceLayout>(MAX_EMOTES)
    private val actionIds = Array(MAX_EMOTES) { mutableListOf<Int>() }
    private var slots = PreviewSlots(null)
    private var dragging: PreviewSlots.Drag? = null
    private var onRemove: (Int) -> Unit = {}
    private var onSwap: (Int, Int) -> Unit = { _, _ -> }
    private val removeTarget = TextView(context).apply {
        setBackgroundResource(R.drawable.bg_preview_remove)
        setText(R.string.preview_remove_target)
        setTextColor(context.getColor(R.color.wuwa_danger))
        setAutoSizeTextTypeUniformWithConfiguration(9, 14, 1, TypedValue.COMPLEX_UNIT_SP)
        gravity = Gravity.CENTER
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        visibility = INVISIBLE
    }
    private val slotBackgrounds = arrayOfNulls<ImageView>(MAX_EMOTES)
    private val slotImages = arrayOfNulls<ImageView>(MAX_EMOTES)
    private var filledCount = 0

    init {
        val base = ImageView(context).apply {
            setImageResource(R.drawable.ui_preview)
            scaleType = ImageView.ScaleType.FIT_XY
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        place(base, 64f, 31f, 228f, 207f)
        art.align(PreviewGeometry.outfit(null, null))
        place(art.mask, 28f, -62f, 300f, 300f)

        val slotX = floatArrayOf(19f, 5f, 5f, 17f, 48f)
        val slotY = floatArrayOf(196f, 151f, 94f, 41f, 0f)
        val slotW = floatArrayOf(60f, 52f, 51f, 59f, 62f)
        val slotH = floatArrayOf(61f, 54f, 53f, 60f, 62f)
        val imageNudgeY = floatArrayOf(0f, -2f, 4f, 2f, 0f)
        for (index in 0 until MAX_EMOTES) {
            val w = slotW[index]
            val h = slotH[index]
            val slot = ReferenceLayout(context, w, h).apply {
                isFocusable = true
                isEnabled = false
                setOnLongClickListener { startSlotDrag(it, index) }
                setOnDragListener { view, event -> handleDrag(view, event, index) }
            }
            buttons.add(slot)
            val background = ImageView(context).apply {
                scaleType = ImageView.ScaleType.FIT_XY
                importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            slot.place(background, 0f, 0f, w, h)
            val image = ImageView(context).apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
                importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            slot.place(image, (w - 40f) / 2f, (h - 40f) / 2f + imageNudgeY[index], 40f, 40f)
            place(slot, slotX[index], slotY[index], w, h)
            slotBackgrounds[index] = background
            slotImages[index] = image
        }
        // Keep the destructive target away from the compact fan, and only expose it during a drag.
        place(removeTarget, 156f, 73f, 152f, 114f)
        removeTarget.setOnDragListener { view, event -> handleDrag(view, event, null) }
        updateSlots(emptyList())
    }

    /** Bind account IDs and geometry immediately, independent of asynchronous bitmap completion. */
    fun bindSlots(
        profile: UserProfile?,
        artwork: Artwork?,
        onClick: (Int?) -> Unit,
        onRemove: (Int) -> Unit,
        onSwap: (Int, Int) -> Unit,
    ): List<Int> {
        finishDrag()
        val bound = PreviewSlots(profile)
        if (slots.ids != bound.ids || filledCount != bound.ids.size) {
            filledCount = bound.ids.size
            updateSlots(emptyList())
        }
        slots = bound
        this.onRemove = onRemove
        this.onSwap = onSwap
        art.align(PreviewGeometry.outfit(profile?.character, artwork))
        buttons.forEachIndexed { index, button ->
            button.cancelPendingInputEvents()
            button.isPressed = false
            button.isEnabled = profile != null
            val emote = bound.emotes.getOrNull(index)
            button.contentDescription = if (emote == null) {
                context.getString(R.string.preview_slot_empty, index + 1)
            } else {
                val name = emote.name.ifBlank { context.getString(R.string.preview_emote_fallback, emote.id) }
                context.getString(R.string.preview_slot_filled, index + 1, name)
            }
            button.setOnClickListener {
                if (slots === bound && dragging == null) onClick(emote?.id)
            }
            bindSlotActions(button, index)
        }
        return bound.ids
    }

    /** Offer the same actions without a precise drag for TalkBack and switch access. */
    private fun bindSlotActions(button: View, index: Int) {
        val ids = actionIds[index]
        ids.forEach { ViewCompat.removeAccessibilityAction(button, it) }
        ids.clear()
        val drag = slots.dragFrom(index)
        button.isLongClickable = drag != null
        if (drag == null) return
        ids += ViewCompat.addAccessibilityAction(button, context.getString(R.string.preview_remove_action)) { _, _ ->
            commitDrop(drag, null)
        }
        for (other in slots.ids.indices) {
            if (slots.swapTarget(drag, other) == null) continue
            val label = context.getString(R.string.preview_swap_action, other + 1)
            ids += ViewCompat.addAccessibilityAction(button, label) { _, _ -> commitDrop(drag, other) }
        }
    }

    /** Leave scrolling to RecyclerView until Android recognizes a long press on an occupied slot. */
    private fun startSlotDrag(view: View, index: Int): Boolean {
        if (dragging != null || !view.isAttachedToWindow || !view.isEnabled) return false
        val drag = slots.dragFrom(index) ?: return false
        dragging = drag
        removeTarget.visibility = VISIBLE
        parent?.requestDisallowInterceptTouchEvent(true)
        val started = view.startDragAndDrop(ClipData.newPlainText("emote", ""), View.DragShadowBuilder(view), drag, 0)
        if (started) view.alpha = 0.5f else finishDrag()
        // Even a refused drag must not turn a long press into a navigation tap.
        return true
    }

    /** Only local, still-bound drags can highlight a valid target or commit a drop. */
    private fun handleDrag(view: View, event: DragEvent, index: Int?): Boolean {
        val drag = dragging ?: return false
        if (event.localState !== drag) return false
        when (event.action) {
            DragEvent.ACTION_DRAG_ENTERED -> {
                if (index == null || slots.swapTarget(drag, index) != null) highlight(view, true)
            }
            DragEvent.ACTION_DRAG_EXITED -> highlight(view, false)
            DragEvent.ACTION_DROP -> return commitDrop(drag, index)
            DragEvent.ACTION_DRAG_ENDED -> finishDrag()
        }
        return true
    }

    /** A null target is the distinct removal zone, never an unoccupied numbered slot. */
    private fun commitDrop(drag: PreviewSlots.Drag, index: Int?): Boolean {
        if (!isAttachedToWindow) return false
        val source = slots.source(drag) ?: return false
        if (index == null) {
            onRemove(source)
        } else {
            val target = slots.swapTarget(drag, index) ?: return false
            onSwap(source, target)
        }
        return true
    }

    /** Enlarge only the local drop target, without relaying out the list. */
    private fun highlight(view: View, active: Boolean) {
        val scale = if (active) 1.08f else 1f
        view.scaleX = scale
        view.scaleY = scale
    }

    /** Clear local state on drop, cancellation, recycling or a new binding. */
    private fun finishDrag() {
        if (dragging == null) return
        dragging = null
        removeTarget.visibility = INVISIBLE
        highlight(removeTarget, false)
        buttons.forEach {
            it.alpha = 1f
            highlight(it, false)
        }
        parent?.requestDisallowInterceptTouchEvent(false)
    }

    /** The holder may be detached before the system dispatches the end of a drag. */
    override fun onDetachedFromWindow() {
        finishDrag()
        super.onDetachedFromWindow()
    }

    fun setOutfit(
        character: Bitmap?,
        accessory: Bitmap?,
        emoteBitmaps: List<Bitmap?>,
        emoteCount: Int = emoteBitmaps.count { it != null },
    ) {
        art.character.setImageBitmap(character)
        art.accessory.setImageBitmap(accessory)
        filledCount = emoteCount.coerceIn(0, MAX_EMOTES)
        updateSlots(emoteBitmaps)
    }

    fun clearOutfit() {
        art.character.setImageDrawable(null)
        art.accessory.setImageDrawable(null)
        filledCount = 0
        updateSlots(emptyList())
    }

    private fun updateSlots(emoteBitmaps: List<Bitmap?>) {
        for (index in 0 until MAX_EMOTES) {
            val filled = index < filledCount
            val background = slotBackgrounds[index] ?: continue
            val image = slotImages[index] ?: continue
            background.setImageResource(if (filled) FILLED_IDS[index] else EMPTY_IDS[index])
            if (filled) {
                image.setImageBitmap(emoteBitmaps.getOrNull(index))
            } else {
                image.setImageResource(R.drawable.ui_emote_add)
            }
        }
    }

    private companion object {
        const val MAX_EMOTES = AppearanceRules.MAX_EMOTES
        val FILLED_IDS = intArrayOf(
            R.drawable.ui_emote_slot_1_filled,
            R.drawable.ui_emote_slot_2_filled,
            R.drawable.ui_emote_slot_3_filled,
            R.drawable.ui_emote_slot_4_filled,
            R.drawable.ui_emote_slot_5_filled,
        )
        val EMPTY_IDS = intArrayOf(
            R.drawable.ui_emote_slot_1,
            R.drawable.ui_emote_slot_2,
            R.drawable.ui_emote_slot_3,
            R.drawable.ui_emote_slot_4,
            R.drawable.ui_emote_slot_5,
        )
    }
}
