package cn.ogay.wta.feature.common

import androidx.annotation.ColorRes
import androidx.annotation.StringRes
import cn.ogay.wta.R
import cn.ogay.wta.core.model.AssetType
import cn.ogay.wta.core.model.Rarity

/** Resource mapping shared by cards, dialogs, atlas sections and synthesis UI. */
object CollectionLabels {
    @StringRes
    fun typeLabelRes(type: AssetType?): Int = when (type) {
        AssetType.CHARACTER_SKIN -> R.string.item_type_character
        AssetType.ACCESSORY -> R.string.item_type_accessory
        AssetType.EMOTE -> R.string.item_type_emote
        null -> R.string.item_type_unknown
    }

    @StringRes
    fun rarityLabelRes(rarity: Rarity): Int = when (rarity) {
        Rarity.COMMON -> R.string.item_rarity_common
        Rarity.UNCOMMON -> R.string.item_rarity_uncommon
        Rarity.RARE -> R.string.item_rarity_rare
        Rarity.EPIC -> R.string.item_rarity_epic
        Rarity.UNKNOWN -> R.string.item_rarity_unknown
    }

    @ColorRes
    fun rarityColorRes(rarity: Rarity): Int = when (rarity) {
        Rarity.COMMON -> R.color.rarity_common
        Rarity.UNCOMMON -> R.color.rarity_uncommon
        Rarity.RARE -> R.color.rarity_rare
        Rarity.EPIC -> R.color.rarity_epic
        Rarity.UNKNOWN -> R.color.rarity_unknown
    }
}
