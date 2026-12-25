package cn.ogay.wta.core.model

/**
 * A normalized card view model shared by the bag and atlas grids.
 */
data class CollectionCardModel(
    val assetId: Int,
    val type: AssetType?,
    val name: String,
    val rarity: Rarity,
    val imageUrl: String?,
    val quantity: Int?,
    val owned: Boolean,
    val favorite: Boolean,
    val equipped: Boolean,
    val roleId: Int = 0,
    val seriesCode: String? = null,
    val seriesName: String? = null,
    val isNew: Boolean = false,
)

/** Derive choices from the entire current category, never the page or its filtered subset. */
data class CollectionFilterOptions(
    val roles: List<Pair<Int, String>> = emptyList(),
    val series: List<Pair<String, String>> = emptyList(),
    val rarities: List<Rarity> = emptyList(),
) {
    companion object {
        /** Do not expose empty role/series selectors for e.g. universal accessories. */
        fun from(cards: List<CollectionCardModel>, index: CatalogIndex): CollectionFilterOptions = CollectionFilterOptions(
            roles = cards.map { it.roleId }.filter { it > 0 }.distinct().sorted().map { it to index.roleLabel(it) },
            series = cards.mapNotNull { card ->
                card.seriesCode?.let { code -> code to (card.seriesName?.takeIf(String::isNotBlank) ?: code) }
            }.distinctBy { it.first }.sortedBy { it.second },
            rarities = cards.map { it.rarity }.distinct().sorted(),
        )
    }
}

/** Fast lookup of owned rows used by the atlas and synthesis screens. */
class BagIndex(bags: List<BagAsset>, index: CatalogIndex) {
    private val byTypeAndId = buildMap {
        for (bag in bags) {
            if (bag.assetId <= 0 || bag.quantity <= 0) continue
            // Missing type metadata is safe to infer only when exactly one catalog type matches.
            val type = if (bag.assetType.isBlank()) {
                AssetType.entries.singleOrNull { index.item(it, bag.assetId) != null }
            } else {
                bag.type
            } ?: continue
            put(type to bag.assetId, bag)
        }
    }

    fun find(type: AssetType, assetId: Int): BagAsset? = byTypeAndId[type to assetId]
}

fun bagCardModel(
    bag: BagAsset,
    index: CatalogIndex,
    profile: UserProfile?,
    isNew: Boolean = false,
): CollectionCardModel {
    val resolvedType = bag.type ?: index.itemById(bag.assetId)?.type
    val item = resolvedType?.let { index.item(it, bag.assetId) } ?: index.itemById(bag.assetId)
    val rarity = bag.rarityValue.takeIf { it != Rarity.UNKNOWN } ?: item?.rarity ?: Rarity.UNKNOWN
    val type = resolvedType ?: item?.type
    val series = bag.seriesName.takeIf { it.isNotBlank() }
    return CollectionCardModel(
        assetId = bag.assetId,
        type = type,
        name = displayName(item, bag.assetName, bag.assetId),
        rarity = rarity,
        imageUrl = item?.thumbnail?.url ?: item?.image?.url,
        quantity = bag.quantity,
        owned = true,
        favorite = bag.favorite,
        equipped = isEquipped(type, bag.assetId, profile),
        roleId = bag.roleIdValue.takeIf { it > 0 } ?: item?.roleId ?: 0,
        seriesCode = item?.seriesCode?.takeIf { it.isNotBlank() } ?: series,
        seriesName = item?.seriesName?.takeIf { it.isNotBlank() } ?: series,
        isNew = isNew,
    )
}

fun atlasCardModel(
    item: CatalogItem,
    bags: BagIndex,
    profile: UserProfile?,
): CollectionCardModel {
    val bag = bags.find(item.type, item.assetId)
    return CollectionCardModel(
        assetId = item.assetId,
        type = item.type,
        name = displayName(item, bag?.assetName.orEmpty(), item.assetId),
        rarity = item.rarity,
        imageUrl = item.thumbnail?.url ?: item.image?.url,
        quantity = bag?.quantity,
        owned = bag != null,
        favorite = bag?.favorite == true,
        equipped = isEquipped(item.type, item.assetId, profile),
        roleId = item.roleId,
        seriesCode = item.seriesCode?.takeIf { it.isNotBlank() } ?: item.seriesName?.takeIf { it.isNotBlank() },
        seriesName = item.seriesName,
    )
}

private fun displayName(item: CatalogItem?, apiName: String, assetId: Int): String =
    item?.displayName?.takeIf { it.isNotBlank() }
        ?: apiName.takeIf { it.isNotBlank() }
        ?: "#$assetId"

private fun isEquipped(type: AssetType?, assetId: Int, profile: UserProfile?): Boolean {
    if (profile == null) return false
    return when (type) {
        AssetType.CHARACTER_SKIN -> profile.character?.id == assetId
        AssetType.ACCESSORY -> assetId > 0 && profile.accessory?.id == assetId
        AssetType.EMOTE -> profile.emote.any { it.id == assetId }
        null -> false
    }
}
