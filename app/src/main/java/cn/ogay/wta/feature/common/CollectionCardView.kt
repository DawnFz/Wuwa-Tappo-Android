package cn.ogay.wta.feature.common

import android.content.Context
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.TouchDelegate
import android.widget.ImageView
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.content.res.ResourcesCompat
import androidx.core.graphics.createBitmap
import androidx.core.view.isVisible
import cn.ogay.wta.R
import cn.ogay.wta.core.model.AssetType
import cn.ogay.wta.core.model.CollectionCardModel
import cn.ogay.wta.core.model.Rarity
import cn.ogay.wta.core.ui.LocalArtCache
import cn.ogay.wta.core.ui.MaskedLayout
import cn.ogay.wta.core.ui.ReferenceLayout
import cn.ogay.wta.core.ui.RemoteImageLoader
import cn.ogay.wta.core.ui.bindTo

/**
 * Collection card rebuilt from the original 120x141 artwork: rarity frame,
 * equipped glow, masked thumbnail, type glyph, favorite star, quantity notch
 * and truncated name. All child positions scale with the card width.
 */
class CollectionCardView(context: Context) : ReferenceLayout(context, 120f, 141f) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val frameRect = RectF()
    private val glowRect = RectF()
    private val dimFilter = PorterDuffColorFilter(Color.rgb(221, 199, 172), PorterDuff.Mode.SRC_IN)

    private val thumbLayer = MaskedLayout(context, 110f, 97f, R.drawable.ui_thumb_common, drawPlate = true)
    private val photo = ImageView(context).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val typeBoxBackground = GradientDrawable().apply {
        setColor(Color.rgb(253, 249, 237))
    }
    private val quantityBackground = GradientDrawable().apply {
        setColor(Color.rgb(253, 249, 237))
    }
    private val typeBox = ReferenceLayout(context, 26f, 24f).apply {
        background = typeBoxBackground
    }
    private val typeIcon = ImageView(context).apply {
        scaleType = ImageView.ScaleType.FIT_CENTER
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val nameView = TextView(context).apply {
        gravity = Gravity.CENTER
        maxLines = 1
        includeFontPadding = false
        ellipsize = android.text.TextUtils.TruncateAt.END
        setTextColor(ContextCompat.getColor(context, R.color.wuwa_text_primary))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        typeface = ResourcesCompat.getFont(context, R.font.wuwa_medium)
    }
    private val quantityView = TextView(context).apply {
        gravity = Gravity.CENTER
        includeFontPadding = false
        setTextColor(ContextCompat.getColor(context, R.color.wuwa_text_secondary))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
        typeface = ResourcesCompat.getFont(context, R.font.wuwa_medium)
        background = quantityBackground
    }
    private val favoriteView = ImageView(context).apply {
        scaleType = ImageView.ScaleType.FIT_CENTER
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    // Preserve the original 19-unit star while giving it a separate, much larger tap area.
    private val favoriteTarget = ReferenceLayout(context, 54f, 52f).apply {
        place(favoriteView, 23f, 12f, 19f, 19f)
    }
    private val newBadge = TextView(context).apply {
        setBackgroundResource(R.drawable.bg_card_new)
        setText(R.string.bag_new_badge)
        setTextColor(ContextCompat.getColor(context, R.color.wuwa_paper))
        typeface = ResourcesCompat.getFont(context, R.font.wuwa_bold)
        gravity = Gravity.CENTER
        includeFontPadding = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val unownedView = ImageView(context).apply {
        setImageResource(R.drawable.ui_card_unowned)
        scaleType = ImageView.ScaleType.FIT_XY
        alpha = 0.7f
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private var equipped = false
    private var cardArt: CardArt? = null

    init {
        setWillNotDraw(false)
        typeBox.place(typeIcon, 4f, 3f, 18f, 18f)
        thumbLayer.place(photo, 0f, 0f, 110f, 97f)
        place(thumbLayer, 5f, 4f, 110f, 97f)
        place(typeBox, 2f, 80f, 26f, 24f)
        place(nameView, 12.5f, 105f, 95f, 28f)
        place(quantityView, 89f, 80f, 29f, 30f)
        place(favoriteTarget, 66f, 0f, 54f, 52f)
        place(newBadge, 9f, 10f, 26f, 21f)
        place(unownedView, 0f, 0f, 120f, 139f)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (cardArt != null) return
        frames.bindTo(this, R.drawable.ui_atlas_frame) {
            cardArt = it
            invalidate()
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0) return
        val minTarget = (48 * resources.displayMetrics.density).toInt()
        touchDelegate = if (favoriteTarget.isVisible) {
            TouchDelegate(Rect((w - minTarget).coerceAtLeast(0), 0, w, minTarget.coerceAtMost(h)), favoriteTarget)
        } else {
            null
        }
        val widthDp = w / resources.displayMetrics.density
        val factor = widthDp / 120f
        newBadge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f * factor)
        nameView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f * factor)
        quantityView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f * factor)
        val radius = w / 120f * 15f
        typeBoxBackground.cornerRadii = floatArrayOf(0f, 0f, radius, radius, 0f, 0f, radius, radius)
        quantityBackground.cornerRadii = floatArrayOf(radius, radius, 0f, 0f, radius, radius, 0f, 0f)
    }

    /** A recycled card must drop both its old callback and its previous unread state. */
    fun bind(
        model: CollectionCardModel,
        imageLoader: RemoteImageLoader?,
        requestPx: Int,
        onToggleFavorite: ((CollectionCardModel) -> Unit)? = null,
    ) {
        nameView.text = model.name
        val quantity = model.quantity ?: 0
        quantityView.visibility = if (model.owned && quantity > 1) VISIBLE else GONE
        val quantityText = if (quantity > 99) "99+" else quantity.toString()
        quantityView.text = quantityText
        updateQuantityWidth(quantityText.length)
        newBadge.visibility = if (model.isNew && model.owned) VISIBLE else GONE
        favoriteTarget.visibility = if (model.owned) VISIBLE else GONE
        val interactive = model.owned && onToggleFavorite != null
        favoriteTarget.setOnClickListener(if (interactive) OnClickListener { onToggleFavorite(model) } else null)
        favoriteTarget.isClickable = interactive
        favoriteTarget.isFocusable = interactive
        val action = if (model.favorite) R.string.item_dialog_unfavorite else R.string.item_dialog_favorite
        favoriteTarget.contentDescription = if (interactive) context.getString(
            R.string.card_favorite_action, context.getString(action), model.name,
        ) else null
        favoriteView.setImageResource(if (model.favorite) R.drawable.ui_favorite_on else R.drawable.ui_favorite_off)
        unownedView.visibility = if (!model.owned) VISIBLE else GONE
        equipped = model.equipped
        thumbLayer.setMask(thumbRes(model.rarity))
        typeIcon.setImageResource(typeIconRes(model.type))
        val artScale = when (model.type) {
            AssetType.CHARACTER_SKIN -> 1.14f
            AssetType.ACCESSORY -> 1.40f
            else -> 1.10f
        }
        // Photo belongs to thumbLayer (not to the card itself); zoom it inside the mask box.
        thumbLayer.updatePlacement(
            photo,
            55f - 55f * artScale,
            48.5f - 48.5f * artScale,
            110f * artScale,
            97f * artScale,
        )
        contentDescription = buildContentDescription(model)
        if (imageLoader != null) {
            imageLoader.bind(photo, model.imageUrl, requestPx, requestPx)
        } else {
            RemoteImageLoader.clear(photo)
        }
        invalidate()
    }

    /** Show synthesis surplus, including zero, without exposing a favorite action. */
    fun bindMaterial(model: CollectionCardModel, imageLoader: RemoteImageLoader, requestPx: Int) {
        bind(model, imageLoader, requestPx)
        favoriteTarget.visibility = GONE
        quantityView.visibility = VISIBLE
    }

    /** Release the recycled photo and callbacks without dropping the shared frame or mask. */
    internal fun recycle() {
        RemoteImageLoader.clear(photo)
        setOnClickListener(null)
        favoriteTarget.setOnClickListener(null)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val scale = width / 120f
        val art = cardArt ?: return
        if (equipped) {
            glowRect.set(-12f * scale, -12f * scale, 132f * scale, 151f * scale)
            canvas.drawBitmap(art.glow, null, glowRect, paint)
        } else {
            frameRect.set(0f, 2f * scale, width.toFloat(), 141f * scale)
            paint.colorFilter = dimFilter
            canvas.drawBitmap(art.frame, null, frameRect, paint)
            paint.colorFilter = null
        }
        frameRect.set(0f, 0f, width.toFloat(), 139f * scale)
        canvas.drawBitmap(art.frame, null, frameRect, paint)
    }

    private fun buildContentDescription(model: CollectionCardModel): String {
        val typeLabel = context.getString(CollectionLabels.typeLabelRes(model.type))
        val parts = mutableListOf(model.name, typeLabel)
        if (model.rarity != Rarity.UNKNOWN) {
            parts += context.getString(CollectionLabels.rarityLabelRes(model.rarity))
        }
        parts += context.getString(if (model.owned) R.string.atlas_owned else R.string.atlas_unowned)
        if (model.equipped) parts += context.getString(R.string.item_equipped)
        if (model.favorite) parts += context.getString(R.string.item_favorite_on)
        if (model.isNew) parts += context.getString(R.string.bag_new_item)
        return parts.joinToString("，")
    }

    /** The quantity tab hugs the right edge; its width follows the original 19/29/40 reference widths. */
    private fun updateQuantityWidth(length: Int) {
        val referenceWidth = when {
            length <= 1 -> 19f
            length == 2 -> 29f
            else -> 40f
        }
        updatePlacement(quantityView, 118f - referenceWidth, 80f, referenceWidth, 30f)
    }

    private fun thumbRes(rarity: Rarity): Int = when (rarity) {
        Rarity.COMMON -> R.drawable.ui_thumb_common
        Rarity.UNCOMMON -> R.drawable.ui_thumb_uncommon
        Rarity.RARE -> R.drawable.ui_thumb_rare
        Rarity.EPIC -> R.drawable.ui_thumb_epic
        Rarity.UNKNOWN -> R.drawable.ui_thumb_common
    }

    private fun typeIconRes(type: AssetType?): Int = when (type) {
        AssetType.CHARACTER_SKIN -> R.drawable.ui_type_character
        AssetType.ACCESSORY -> R.drawable.ui_type_accessory
        AssetType.EMOTE -> R.drawable.ui_type_emote
        null -> R.drawable.ui_type_accessory
    }
}

private data class CardArt(val frame: Bitmap, val glow: Bitmap)

/** Both variants share the decoded frame and pre-rendered glow; never generate them in onDraw. */
private val frames = LocalArtCache { resources: Resources, resource ->
    val frame = BitmapFactory.decodeResource(resources, resource) ?: return@LocalArtCache null
    val glow = createBitmap(144, 163, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(glow)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    val rect = RectF(12f, 12f, 132f, 151f)
    paint.colorFilter = PorterDuffColorFilter(Color.rgb(255, 209, 102), PorterDuff.Mode.SRC_IN)
    paint.maskFilter = BlurMaskFilter(6f, BlurMaskFilter.Blur.NORMAL)
    canvas.drawBitmap(frame, null, rect, paint)
    paint.maskFilter = null
    paint.colorFilter = PorterDuffColorFilter(Color.rgb(255, 225, 121), PorterDuff.Mode.SRC_IN)
    val offsetX = floatArrayOf(0f, 4f, 0f, -4f)
    val offsetY = floatArrayOf(-4f, 0f, 6f, 0f)
    for (index in offsetX.indices) {
        val shifted = RectF(rect)
        shifted.offset(offsetX[index], offsetY[index])
        canvas.drawBitmap(frame, null, shifted, paint)
    }
    CardArt(frame, glow)
}
