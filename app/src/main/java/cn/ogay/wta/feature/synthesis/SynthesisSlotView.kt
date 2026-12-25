package cn.ogay.wta.feature.synthesis

import android.content.Context
import android.widget.FrameLayout
import android.widget.ImageView
import cn.ogay.wta.R
import cn.ogay.wta.core.model.Rarity
import cn.ogay.wta.core.ui.ReferenceLayout
import cn.ogay.wta.core.ui.RemoteImageLoader
import cn.ogay.wta.feature.synthesis.SynthesisSlotGeometry.ADD_SIZE
import cn.ogay.wta.feature.synthesis.SynthesisSlotGeometry.ART_SCALE
import cn.ogay.wta.feature.synthesis.SynthesisSlotGeometry.REFERENCE_HEIGHT
import cn.ogay.wta.feature.synthesis.SynthesisSlotGeometry.REFERENCE_WIDTH
import kotlin.math.roundToInt

/**
 * One synthesis material slot rebuilt from the official PC layout: a 79x75
 * framed tile, the rarity-colored tile background while occupied, art zoomed
 * to 110% and the 66x66 add icon while empty.
 */
class SynthesisSlotView(context: Context) : FrameLayout(context) {
    private val stage = ReferenceLayout(context, REFERENCE_WIDTH, REFERENCE_HEIGHT)
    private val frame = ImageView(context).apply {
        bindSynthesisArt(R.drawable.ui_synthesis_slot)
        scaleType = ImageView.ScaleType.FIT_XY
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val tile = ImageView(context).apply {
        scaleType = ImageView.ScaleType.FIT_XY
        visibility = INVISIBLE
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val add = ImageView(context).apply {
        bindSynthesisArt(R.drawable.ui_synthesis_add)
        scaleType = ImageView.ScaleType.FIT_XY
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val image = ImageView(context).apply {
        scaleType = ImageView.ScaleType.FIT_CENTER
        visibility = INVISIBLE
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    init {
        stage.clipChildren = false
        stage.place(frame, 0f, 0f, REFERENCE_WIDTH, REFERENCE_HEIGHT)
        stage.place(tile, 0f, 0f, REFERENCE_WIDTH, REFERENCE_HEIGHT)
        stage.place(
            add, (REFERENCE_WIDTH - ADD_SIZE) / 2f, (REFERENCE_HEIGHT - ADD_SIZE) / 2f, ADD_SIZE, ADD_SIZE,
        )
        // Keep the enlarged artwork centered on its material tile.
        stage.place(
            image,
            REFERENCE_WIDTH * (1f - ART_SCALE) / 2f,
            SynthesisSlotGeometry.artworkTop(),
            REFERENCE_WIDTH * ART_SCALE,
            REFERENCE_HEIGHT * ART_SCALE,
        )
        addView(stage, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        clipChildren = false
        clipToPadding = false
        isClickable = true
        isFocusable = true
    }

    fun bind(
        url: String?,
        name: String?,
        rarity: Rarity?,
        imageLoader: RemoteImageLoader,
        requestPx: Int,
        slotIndex: Int,
    ) {
        // A selected id still occupies its slot when its artwork is unavailable.
        val filled = name != null
        add.visibility = if (filled) INVISIBLE else VISIBLE
        tile.visibility = if (filled) VISIBLE else INVISIBLE
        image.visibility = if (filled) VISIBLE else INVISIBLE
        if (filled) {
            tile.bindSynthesisTile(rarity)
            imageLoader.bind(image, url, requestPx, requestPx)
        } else {
            imageLoader.bind(image, null, requestPx, requestPx)
        }
        contentDescription = if (filled) {
            context.getString(R.string.synthesis_slot_selected, name.orEmpty())
        } else {
            context.getString(R.string.synthesis_slot_description, slotIndex + 1) +
                "，" + context.getString(R.string.synthesis_slot_empty)
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val desiredHeight = (width * REFERENCE_HEIGHT / REFERENCE_WIDTH).roundToInt()
        val height = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.EXACTLY) {
            MeasureSpec.getSize(heightMeasureSpec)
        } else {
            resolveSize(desiredHeight, heightMeasureSpec)
        }
        setMeasuredDimension(width, height)
        stage.measure(
            MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY),
        )
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        stage.layout(0, 0, right - left, bottom - top)
    }
}
