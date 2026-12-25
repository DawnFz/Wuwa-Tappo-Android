package cn.ogay.wta.feature.bag

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.widget.ImageView
import cn.ogay.wta.R
import cn.ogay.wta.core.model.CatalogIndex
import cn.ogay.wta.core.model.PresetEntry
import cn.ogay.wta.core.ui.ReferenceLayout
import cn.ogay.wta.core.ui.RemoteImageLoader

/**
 * One preset slot from the original 105x105 grid: rounded slot plate, masked
 * character preview and optional accessory overlay. A null preset renders the
 * add icon so the free slot can save the current outfit.
 */
class PresetIconView(context: Context) : ReferenceLayout(context, 105f, 105f) {
    private val plate = ImageView(context).apply {
        scaleType = ImageView.ScaleType.FIT_XY
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val art = PreviewArtwork(context, 105f, R.drawable.ui_preset_mask)
    private val density = resources.displayMetrics.density
    private val selectedBorder = GradientDrawable().apply {
        cornerRadius = 10f * density
    }
    private val changeDot = View(context).apply {
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(context.getColor(R.color.wuwa_danger))
            setStroke(density.toInt().coerceAtLeast(1), context.getColor(R.color.wuwa_paper))
        }
        visibility = GONE
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    init {
        place(plate, 0f, 0f, 105f, 105f)
        place(art.mask, 0f, 0f, 105f, 105f)
        place(changeDot, 71f, 8f, 26f, 26f)
        isClickable = true
        isFocusable = true
    }

    /** Rebind art and status together so recycled or empty slots retain no selection marker. */
    fun bind(
        preset: PresetEntry?,
        index: CatalogIndex?,
        imageLoader: RemoteImageLoader,
        requestPx: Int,
        selected: Boolean,
        modified: Boolean,
    ) {
        val hasPreset = preset != null
        val character = preset?.let { index?.character(it.characterAssetId) }
        val accessory = preset?.let { index?.accessory(it.accessoryAssetId) }
        showSelection(hasPreset && selected, modified)
        plate.setImageResource(if (hasPreset) R.drawable.ui_slot else R.drawable.ui_preset_add)
        art.mask.visibility = if (hasPreset) VISIBLE else GONE
        art.align(PreviewGeometry.preset(preset, character?.image))
        imageLoader.bind(art.character, character?.image?.url ?: character?.thumbnail?.url, requestPx, requestPx)
        imageLoader.bind(art.accessory, accessory?.image?.url, requestPx, requestPx)
    }

    /** Drop both remote layers before the header enters the recycler pool. */
    internal fun recycle() {
        RemoteImageLoader.clear(art.character)
        RemoteImageLoader.clear(art.accessory)
        setOnClickListener(null)
    }

    /** A warm border indicates the active preset; a second visual cue marks unsaved changes. */
    private fun showSelection(active: Boolean, modified: Boolean) {
        isSelected = active
        changeDot.visibility = if (active && modified) VISIBLE else GONE
        if (!active) {
            foreground = null
            stateDescription = null
            return
        }
        val edge = if (modified) R.color.wuwa_switch_on else R.color.wuwa_button_edge
        selectedBorder.setStroke((2f * density).toInt().coerceAtLeast(1), context.getColor(edge))
        foreground = selectedBorder
        stateDescription = context.getString(
            if (modified) R.string.preview_preset_modified else R.string.preview_preset_selected,
        )
    }
}
