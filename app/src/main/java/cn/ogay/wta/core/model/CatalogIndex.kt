package cn.ogay.wta.core.model

/**
 * Pre-indexed view over a [Catalog]. Sharing it across readers of the same snapshot avoids
 * linear scans while binding hundreds of collection cards.
 */
class CatalogIndex(val catalog: Catalog) {
    private val byTypeAndId: Map<Pair<AssetType, Int>, CatalogItem> =
        catalog.allItems.associateBy { it.type to it.assetId }
    /** Unique typed entries, even if the source repeated a catalog row. */
    val items: Collection<CatalogItem> get() = byTypeAndId.values
    private val byId: Map<Int, CatalogItem> = items.associateBy { it.assetId }

    val roles: List<Pair<Int, String>> = buildRoles()
    val series: List<Pair<String, String>> = buildSeries()
    val maxRarityByType: Map<AssetType, Rarity> = buildMaxRarity()

    fun item(type: AssetType, assetId: Int): CatalogItem? = byTypeAndId[type to assetId]

    fun itemById(assetId: Int): CatalogItem? = byId[assetId]

    fun character(assetId: Int): CatalogItem? = item(AssetType.CHARACTER_SKIN, assetId)

    fun accessory(assetId: Int): CatalogItem? = item(AssetType.ACCESSORY, assetId)

    fun emote(assetId: Int): CatalogItem? = item(AssetType.EMOTE, assetId)

    fun roleLabel(roleId: Int): String =
        roles.firstOrNull { it.first == roleId }?.second ?: "角色 $roleId"

    private fun buildRoles(): List<Pair<Int, String>> =
        catalog.characters
            .filter { it.roleId > 0 }
            .groupBy { it.roleId }
            .map { (roleId, items) ->
                val label = items.firstNotNullOfOrNull { item ->
                    val candidate = item.displayName.substringBefore(" · ").trim()
                    candidate.takeIf { it.isNotBlank() && !it.startsWith("role_") }
                } ?: "角色 $roleId"
                roleId to label
            }
            .sortedBy { it.first }

    private fun buildSeries(): List<Pair<String, String>> =
        catalog.characters
            .mapNotNull { item ->
                val code = item.seriesCode?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                code to (item.seriesName?.takeIf { it.isNotBlank() } ?: code)
            }
            .distinctBy { it.first }
            .sortedBy { it.second }

    private fun buildMaxRarity(): Map<AssetType, Rarity> =
        items
            .filter { it.rarity != Rarity.UNKNOWN }
            .groupBy { it.type }
            .mapNotNull { (type, items) ->
                items.maxByOrNull { it.rarity.ordinal }?.let { type to it.rarity }
            }
            .toMap()
}
