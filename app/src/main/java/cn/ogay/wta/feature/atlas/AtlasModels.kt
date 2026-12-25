package cn.ogay.wta.feature.atlas

import cn.ogay.wta.core.data.CollectionState
import cn.ogay.wta.core.model.AssetType
import cn.ogay.wta.core.model.BagIndex
import cn.ogay.wta.core.model.CatalogIndex
import cn.ogay.wta.core.model.CollectionCardModel
import cn.ogay.wta.core.model.CollectionFilterOptions
import cn.ogay.wta.core.model.Rarity
import cn.ogay.wta.core.model.UserProfile
import cn.ogay.wta.core.model.atlasCardModel

/** All items or one typed catalog, independent of ownership. */
enum class AtlasCategory(val type: AssetType?) {
    ALL(null),
    CHARACTER(AssetType.CHARACTER_SKIN),
    ACCESSORY(AssetType.ACCESSORY),
    EMOTE(AssetType.EMOTE),
}

/** A query survives activity recreation; a new category starts with no hidden conditions. */
data class AtlasFilterState(
    val category: AtlasCategory = AtlasCategory.ALL,
    val roleId: Int? = null,
    val seriesCode: String? = null,
    val rarity: Rarity? = null,
    val collapsedRarities: Set<Rarity> = emptySet(),
    val limit: Int = PAGE_SIZE,
    val missingOnly: Boolean = false,
) {
    val hasActiveFilters: Boolean
        get() = roleId != null || seriesCode != null || rarity != null || missingOnly

    /** Re-selecting the tab is not a reset. */
    fun forCategory(next: AtlasCategory) = if (next == category) this else AtlasFilterState(next)

    /** Clear only this category's query. */
    fun cleared() = AtlasFilterState(category)

    /** Make a newly filtered group visible even if it was previously folded. */
    fun firstPage() = copy(limit = PAGE_SIZE, collapsedRarities = emptySet())

    /** Increase the limit independently applied to each expanded rarity. */
    fun more() = copy(limit = limit + PAGE_SIZE)

    /** Folding does not discard pages already requested. */
    fun toggled(value: Rarity) = copy(
        collapsedRarities = if (value in collapsedRarities) collapsedRarities - value else collapsedRarities + value,
    )

    /** Ownership is a display filter, not part of the collection progress denominator. */
    fun matches(card: CollectionCardModel): Boolean =
        (roleId == null || card.roleId == roleId) &&
            (seriesCode == null || card.seriesCode == seriesCode) &&
            (rarity == null || card.rarity == rarity)

    companion object {
        const val PAGE_SIZE = 60
    }
}

/** A null owned count means the account has not loaded a usable bag yet, not zero ownership. */
data class AtlasHeaderModel(
    val totalCount: Int,
    val ownedCount: Int?,
    val filteredCount: Int,
    val bagNotice: Boolean,
    val filters: AtlasFilterState,
    val options: CollectionFilterOptions,
)

/** Group counts describe the full matching collection, while the footer describes visible pages. */
sealed interface AtlasRow {
    data class Header(val model: AtlasHeaderModel) : AtlasRow
    data class Section(val rarity: Rarity, val count: Int, val ownedCount: Int?, val collapsed: Boolean) : AtlasRow
    data class Card(val model: CollectionCardModel) : AtlasRow
    data class LoadMore(val visibleCount: Int, val totalCount: Int) : AtlasRow
    data class Empty(val complete: Boolean) : AtlasRow
}

/** Build the immutable grid off the UI thread from the same catalog index as the bag. */
object AtlasRowBuilder {
    private val rarityOrder = listOf(Rarity.EPIC, Rarity.RARE, Rarity.UNCOMMON, Rarity.COMMON, Rarity.UNKNOWN)
    private val cardOrder = compareByDescending<CollectionCardModel> { it.owned }
        .thenByDescending { it.favorite }.thenBy { it.assetId }

    /** Derive choices from the entire category, progress from matches and pages from shown cards. */
    fun build(
        index: CatalogIndex,
        state: CollectionState,
        profile: UserProfile?,
        filters: AtlasFilterState,
    ): List<AtlasRow> {
        val snapshot = state.forProfile(profile)
        val bags = BagIndex(if (snapshot.bagsLoaded) snapshot.bags else emptyList(), index)
        val type = filters.category.type
        val category = index.items.mapNotNull { item ->
            if (type == null || type == item.type) atlasCardModel(item, bags, profile) else null
        }
        val matches = category.filter(filters::matches)
        val owned = if (snapshot.bagsLoaded) matches.count { it.owned } else null
        val header = AtlasHeaderModel(
            totalCount = matches.size,
            ownedCount = owned,
            filteredCount = matches.size - if (filters.missingOnly) owned ?: 0 else 0,
            bagNotice = snapshot.bagError != null || snapshot.inventoryPending,
            filters = filters,
            options = CollectionFilterOptions.from(category, index),
        )
        return buildList {
            add(AtlasRow.Header(header))
            if (header.filteredCount == 0) {
                add(AtlasRow.Empty(complete = matches.isNotEmpty() && !header.bagNotice))
            } else {
                appendSections(matches.groupBy { it.rarity }, header)
            }
        }
    }

    /** Folded cards must not consume page slots or keep an otherwise useless footer alive. */
    private fun MutableList<AtlasRow>.appendSections(
        groups: Map<Rarity, List<CollectionCardModel>>,
        header: AtlasHeaderModel,
    ) {
        val filters = header.filters
        val limit = filters.limit.coerceAtLeast(0)
        var visible = 0
        var expanded = 0
        for (rarity in rarityOrder) {
            val group = groups[rarity] ?: continue
            val owned = if (header.ownedCount != null) group.count { it.owned } else null
            val cards = if (filters.missingOnly) group.filterNot { it.owned } else group
            if (cards.isEmpty()) continue
            val collapsed = rarity in filters.collapsedRarities
            add(AtlasRow.Section(rarity, group.size, owned, collapsed))
            if (collapsed) continue
            expanded += cards.size
            val page = cards.sortedWith(cardOrder).take(limit)
            page.forEach { add(AtlasRow.Card(it)) }
            visible += page.size
        }
        if (visible < expanded) add(AtlasRow.LoadMore(visible, expanded))
    }
}
