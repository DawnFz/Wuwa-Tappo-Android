package cn.ogay.wta.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.RectF
import android.text.TextPaint
import androidx.core.content.res.ResourcesCompat
import cn.ogay.wta.R
import cn.ogay.wta.core.model.ChestPlace
import cn.ogay.wta.core.ui.buildClockwiseRoundedRectPath

/** Display snapshot for one compact chest chip docked below [PetFooter]. */
internal data class PetChestSlotUi(
    val place: ChestPlace,
    val visible: Boolean,
    val ready: Boolean,
    val opening: Boolean,
    val countdownText: String,
    val progress: Float,
)

/**
 * Pre-allocated renderer and hit-tester for the self pet's footer-docked chest bar
 * (`y = 216..242`, aligned to the footer's `x = 20..200` edges, zero onDraw allocations).
 */
internal class PetChestBadges(context: Context) {
    private class ChipGeometry(
        val rect: RectF,
        radius: Float,
    ) {
        val path = Path()
        val measure = PathMeasure()
        val length: Float

        init {
            buildClockwiseRoundedRectPath(path, rect, radius)
            measure.setPath(path, false)
            length = measure.length
        }
    }

    private val chipFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        setShadowLayer(2f, 0f, 2f, 0x33000000.toInt())
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val progressPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = STROKE_PROGRESS
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = COLOR_PROGRESS
    }
    private val chestBodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = COLOR_CHEST_BODY
    }
    private val chestLidPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = COLOR_CHEST_LID
    }
    private val chestOutlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.15f
        color = COLOR_TEXT
    }
    private val chestBandPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = COLOR_TEXT
    }
    private val chestClaspPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = COLOR_CREAM
    }
    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = COLOR_TEXT
        typeface = ResourcesCompat.getFont(context, R.font.wuwa_bold)
        textSize = 12.5f
        textAlign = Paint.Align.CENTER
    }
    private val textBaselineOffset = -(textPaint.ascent() + textPaint.descent()) / 2f

    private val leftChip = ChipGeometry(RectF(20f, 216f, 106f, 242f), CORNER_RADIUS)
    private val rightChip = ChipGeometry(RectF(111.5f, 216f, 197.5f, 242f), CORNER_RADIUS)
    private val centerChip = ChipGeometry(RectF(51f, 216f, 166.5f, 242f), CORNER_RADIUS)
    private val progressPath = Path()
    private val tempRect = RectF()

    private var leftSlot: PetChestSlotUi? = null
    private var rightSlot: PetChestSlotUi? = null

    fun update(left: PetChestSlotUi?, right: PetChestSlotUi?): Boolean {
        if (leftSlot == left && rightSlot == right) return false
        leftSlot = left
        rightSlot = right
        return true
    }

    fun clear(): Boolean = update(null, null)

    fun draw(canvas: Canvas) {
        val left = leftSlot?.takeIf { it.visible }
        val right = rightSlot?.takeIf { it.visible }
        when {
            left != null && right != null -> {
                drawChip(canvas, left, leftChip)
                drawChip(canvas, right, rightChip)
            }
            left != null -> drawChip(canvas, left, centerChip)
            right != null -> drawChip(canvas, right, centerChip)
        }
    }

    fun hitTest(x: Float, y: Float, viewWidth: Int): ChestPlace? {
        if (viewWidth <= 0) return null
        val scale = viewWidth / PetOverlayGeometry.ART_SIZE
        val rx = x / scale
        val ry = y / scale
        if (ry < HIT_TOP || ry > HIT_BOTTOM) return null
        val left = leftSlot?.takeIf { it.visible }
        val right = rightSlot?.takeIf { it.visible }
        return when {
            left != null && right != null -> when {
                left.ready && !left.opening && rx in PAIR_LEFT_MIN_X..PAIR_MID_X -> ChestPlace.LEFT
                right.ready && !right.opening && rx in PAIR_MID_X..PAIR_RIGHT_MAX_X -> ChestPlace.RIGHT
                else -> null
            }
            left != null -> left.takeIf { it.ready && !it.opening && rx in SINGLE_MIN_X..SINGLE_MAX_X }?.place
            right != null -> right.takeIf { it.ready && !it.opening && rx in SINGLE_MIN_X..SINGLE_MAX_X }?.place
            else -> null
        }
    }

    private fun drawChip(canvas: Canvas, slot: PetChestSlotUi, chip: ChipGeometry) {
        val label: String
        when {
            slot.opening -> {
                chipFill.color = COLOR_OPENING_BG
                borderPaint.color = COLOR_READY_BORDER
                borderPaint.strokeWidth = STROKE_READY
                canvas.drawPath(chip.path, chipFill)
                canvas.drawPath(chip.path, borderPaint)
                label = "…"
            }

            slot.ready -> {
                chipFill.color = COLOR_READY_BG
                borderPaint.color = COLOR_READY_BORDER
                borderPaint.strokeWidth = STROKE_READY
                canvas.drawPath(chip.path, chipFill)
                canvas.drawPath(chip.path, borderPaint)
                label = "开启"
            }

            else -> {
                chipFill.color = COLOR_COOLDOWN_BG
                borderPaint.color = COLOR_TRACK
                borderPaint.strokeWidth = STROKE_TRACK
                canvas.drawPath(chip.path, chipFill)
                canvas.drawPath(chip.path, borderPaint)
                val charged = (1f - slot.progress.coerceIn(0f, 1f)).coerceIn(0f, 1f)
                if (charged > 0f && chip.length > 0f) {
                    progressPath.reset()
                    chip.measure.getSegment(0f, chip.length * charged, progressPath, true)
                    canvas.drawPath(progressPath, progressPaint)
                }
                label = slot.countdownText.ifEmpty { "00:00" }
            }
        }
        val iconCenterX = chip.rect.left + ICON_OFFSET_X
        drawMiniChest(canvas, iconCenterX, chip.rect.centerY())
        val textCenterX = (chip.rect.left + TEXT_START_OFFSET + chip.rect.right - TEXT_END_PAD) * 0.5f
        canvas.drawText(label, textCenterX, chip.rect.centerY() + textBaselineOffset, textPaint)
    }

    private fun drawMiniChest(canvas: Canvas, cx: Float, cy: Float) {
        val halfW = 7.4f
        val top = cy - 6.0f
        val mid = cy - 1.0f
        val bottom = cy + 6.4f
        tempRect.set(cx - halfW + 0.5f, mid, cx + halfW - 0.5f, bottom)
        canvas.drawRoundRect(tempRect, 1.5f, 1.5f, chestBodyPaint)
        canvas.drawRoundRect(tempRect, 1.5f, 1.5f, chestOutlinePaint)
        tempRect.set(cx - halfW, top, cx + halfW, mid + 0.9f)
        canvas.drawRoundRect(tempRect, 2.2f, 2.2f, chestLidPaint)
        canvas.drawRoundRect(tempRect, 2.2f, 2.2f, chestOutlinePaint)
        tempRect.set(cx - 4.1f, top + 0.6f, cx - 2.7f, bottom - 0.6f)
        canvas.drawRect(tempRect, chestBandPaint)
        tempRect.set(cx + 2.7f, top + 0.6f, cx + 4.1f, bottom - 0.6f)
        canvas.drawRect(tempRect, chestBandPaint)
        tempRect.set(cx - 1.7f, mid - 1.4f, cx + 1.7f, mid + 2.4f)
        canvas.drawRoundRect(tempRect, 0.8f, 0.8f, chestClaspPaint)
        canvas.drawRoundRect(tempRect, 0.8f, 0.8f, chestOutlinePaint)
    }

    private companion object {
        const val CORNER_RADIUS = 11f
        const val STROKE_READY = 2.0f
        const val STROKE_TRACK = 1.6f
        const val STROKE_PROGRESS = 2.2f
        const val ICON_OFFSET_X = 16f
        const val TEXT_START_OFFSET = 26f
        const val TEXT_END_PAD = 5f

        const val HIT_TOP = 212f
        const val HIT_BOTTOM = 248f
        const val PAIR_LEFT_MIN_X = 14f
        const val PAIR_MID_X = 109f
        const val PAIR_RIGHT_MAX_X = 206f
        const val SINGLE_MIN_X = 40f
        const val SINGLE_MAX_X = 180f

        val COLOR_READY_BG = Color.rgb(254, 210, 145)
        val COLOR_OPENING_BG = Color.rgb(246, 215, 166)
        val COLOR_READY_BORDER = Color.rgb(200, 136, 101)
        val COLOR_COOLDOWN_BG = Color.rgb(253, 249, 237)
        val COLOR_TRACK = Color.rgb(239, 224, 202)
        val COLOR_PROGRESS = Color.rgb(217, 147, 82)
        val COLOR_TEXT = Color.rgb(142, 94, 67)
        val COLOR_CHEST_BODY = Color.rgb(231, 183, 124)
        val COLOR_CHEST_LID = Color.rgb(254, 210, 145)
        val COLOR_CREAM = Color.rgb(255, 244, 222)
    }
}
