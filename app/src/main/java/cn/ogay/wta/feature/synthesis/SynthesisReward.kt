package cn.ogay.wta.feature.synthesis

import cn.ogay.wta.core.model.AssetType
import cn.ogay.wta.core.model.BagAsset
import cn.ogay.wta.core.model.CatalogIndex
import cn.ogay.wta.core.model.Rarity
import cn.ogay.wta.core.model.SynthesisResult

/** One metadata snapshot drives the tile, accessibility label and reveal effect. */
internal data class SynthesisReward(val name: String?, val rarity: Rarity, val imageUrl: String?)

/** Resolve a confirmed reward without inventing a tier or borrowing another type's art. */
internal fun SynthesisResult.reward(index: CatalogIndex?, bags: List<BagAsset>): SynthesisReward {
    val type = AssetType.fromApiName(assetType)
    val bag = bags.firstOrNull { it.assetId == assetId && it.quantity > 0 && (type == null || it.type == type) }
    val resolvedType = type ?: bag?.type
    val item = if (resolvedType == null) index?.itemById(assetId) else index?.item(resolvedType, assetId)
    val tier = item?.rarity?.takeUnless { it == Rarity.UNKNOWN }
        ?: Rarity.fromApi(rarity).takeUnless { it == Rarity.UNKNOWN }
        ?: bag?.rarityValue ?: Rarity.UNKNOWN
    val name = item?.displayName?.takeIf { it.isNotBlank() }
        ?: assetName?.takeIf { it.isNotBlank() }
        ?: bag?.assetName?.takeIf { it.isNotBlank() }
    // Use the same centered atlas thumbnail as the bag/atlas cards. The raw
    // image artwork is not centered (and the pet overlay composes layers),
    // which made the result sit off-center inside the tile.
    return SynthesisReward(name, tier, item?.thumbnail?.url ?: item?.image?.url)
}
