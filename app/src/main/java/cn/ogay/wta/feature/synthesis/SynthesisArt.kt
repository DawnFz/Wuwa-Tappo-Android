package cn.ogay.wta.feature.synthesis

import android.widget.ImageView
import androidx.annotation.DrawableRes
import androidx.core.view.doOnAttach
import cn.ogay.wta.R
import cn.ogay.wta.core.model.Rarity
import cn.ogay.wta.core.ui.bindTo
import cn.ogay.wta.core.ui.bundledArt

/** Share the fixed, bundled stage and slot art without decoding on the UI thread. */
internal fun ImageView.bindSynthesisArt(@DrawableRes resource: Int) {
    if (tag == resource && drawable != null) return
    tag = resource
    setImageDrawable(null)
    doOnAttach {
        bundledArt.bindTo(this, resource) { bitmap ->
            if (tag == resource) setImageBitmap(bitmap)
        }
    }
}

/** Use the same tile for a material slot and the resulting reward. */
internal fun ImageView.bindSynthesisTile(rarity: Rarity?) {
    bindSynthesisArt(
        when (rarity) {
            Rarity.UNCOMMON -> R.drawable.ui_synthesis_tile_uncommon
            Rarity.RARE -> R.drawable.ui_synthesis_tile_rare
            Rarity.EPIC -> R.drawable.ui_synthesis_tile_epic
            Rarity.COMMON, Rarity.UNKNOWN, null -> R.drawable.ui_synthesis_tile_common
        },
    )
}
