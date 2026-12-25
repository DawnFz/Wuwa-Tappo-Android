package cn.ogay.wta.feature.bag

import cn.ogay.wta.core.data.AppearanceRules
import cn.ogay.wta.core.data.CollectionState
import cn.ogay.wta.core.data.PresetRules
import cn.ogay.wta.core.data.outfit
import cn.ogay.wta.core.model.AssetType
import cn.ogay.wta.core.model.CatalogIndex
import cn.ogay.wta.core.model.CollectionCardModel
import cn.ogay.wta.core.model.CollectionFilterOptions
import cn.ogay.wta.core.model.PresetEntry
import cn.ogay.wta.core.model.Rarity
import cn.ogay.wta.core.model.UserProfile
import cn.ogay.wta.core.model.bagCardModel
import cn.ogay.wta.core.network.ApiError

/** Recent items preserve server order; other tabs have type-specific filters. */
enum class BagCategory(val type: AssetType?) {
    RECENT(null), CHARACTER(AssetType.CHARACTER_SKIN), ACCESSORY(AssetType.ACCESSORY), EMOTE(AssetType.EMOTE),
}

/** A role's exclusive set is narrower than everything it can currently equip. */
enum class EmoteScope { ALL, EXCLUSIVE, AVAILABLE }

/** One immutable query keeps a category change, filter reset and pagination atomic. */
data class BagQuery(
    val category: BagCategory = BagCategory.RECENT,
    val roleId: Int? = null,
    val seriesCode: String? = null,
    val rarity: Rarity? = null,
    val scope: EmoteScope = EmoteScope.ALL,
    val favoritesOnly: Boolean = false,
    val limit: Int = PAGE_SIZE,
    val locateId: Int? = null,
) {
    /** No filter or target may outlive the tab it was selected in. */
    fun forCategory(next: BagCategory) = if (next == category) this else BagQuery(next)

    /** Manual filter edits always start at page one. */
    fun firstPage() = copy(limit = PAGE_SIZE, locateId = null)

    /** Continue after a page expanded to reveal a linked slot. */
    fun more(visible: Int) = copy(limit = visible + PAGE_SIZE, locateId = null)

    /** Use exactly the same compatibility predicate as the appearance write. */
    fun accepts(card: CollectionCardModel, characterId: Int, index: CatalogIndex): Boolean {
        if (category == BagCategory.RECENT) return true
        if (favoritesOnly && !card.favorite) return false
        if (roleId != null && card.roleId != roleId) return false
        if (seriesCode != null && card.seriesCode != seriesCode) return false
        if (rarity != null && card.rarity != rarity) return false
        if (category != BagCategory.EMOTE || scope == EmoteScope.ALL) return true
        return AppearanceRules.isEmoteCompatible(card.assetId, characterId, index) &&
            (scope == EmoteScope.AVAILABLE || index.emote(card.assetId)?.roleId != 0)
    }

    companion object {
        const val PAGE_SIZE = 24
    }
}

/** Immutable header snapshot, including the same background-built index used for this page of cards. */
data class BagHeaderModel(
    val profile: UserProfile?,
    val index: CatalogIndex?,
    val presets: List<PresetEntry>,
    val canCreatePreset: Boolean,
    val selectedPresetId: Int?,
    val modified: Boolean,
    val bagError: ApiError?,
    val presetError: ApiError?,
    val refreshing: Boolean,
    val bagsLoaded: Boolean,
    val query: BagQuery,
    val options: CollectionFilterOptions,
    val filteredCount: Int,
    val unreadCount: Int,
) {
    val slotCount: Int get() = PresetRules.slotCount(presets.size)
}

sealed interface BagRow {
    data class Header(val model: BagHeaderModel) : BagRow
    data class Card(val model: CollectionCardModel) : BagRow
    data class LoadMore(val visibleCount: Int, val totalCount: Int) : BagRow
    data object Empty : BagRow
}

/** Produce a single scrolling list without rebuilding the page hierarchy. */
object BagRowBuilder {
    /** Resolve sparse metadata once per candidate before applying filters and pagination. */
    fun build(
        profile: UserProfile?,
        index: CatalogIndex?,
        state: CollectionState,
        query: BagQuery,
        preferredPresetId: Int? = null,
    ): List<BagRow> {
        val recent = query.category == BagCategory.RECENT
        val limit = query.limit.coerceAtLeast(0)
        val snapshot = state.forProfile(profile)
        val category = when {
            index == null -> emptySequence()
            recent -> snapshot.bags.asSequence().take(limit)
            else -> snapshot.bags.asSequence().filter {
                (it.type ?: index.itemById(it.assetId)?.type) == query.category.type
            }
        }
        val candidates = if (index == null) emptyList() else category.map {
            bagCardModel(it, index, profile, it.assetId in snapshot.newAssetIds)
        }.toList()
        val options = if (recent || index == null) CollectionFilterOptions() else CollectionFilterOptions.from(candidates, index)
        val filtered = if (recent || index == null) candidates else candidates.filter {
            query.accepts(it, profile?.character?.id ?: 0, index)
        }
        val total = if (recent && index != null) snapshot.bags.size else filtered.size
        val presets = snapshot.presets.take(PresetRules.LIMIT)
        val selected = PresetRules.selected(presets, profile, preferredPresetId)
        val header = BagHeaderModel(
            profile = profile, index = index, presets = presets, canCreatePreset = snapshot.canCreatePreset,
            selectedPresetId = selected?.presetId,
            modified = selected != null && profile != null && !PresetRules.matches(selected, profile.outfit()),
            bagError = snapshot.bagError, presetError = snapshot.presetError, refreshing = snapshot.refreshing,
            bagsLoaded = snapshot.bagsLoaded, query = query, options = options, filteredCount = total,
            unreadCount = snapshot.newAssetIds.size,
        )
        val target = query.locateId?.let { id -> filtered.indexOfFirst { it.assetId == id } } ?: -1
        val targetLimit = if (target < 0) 0 else (target / BagQuery.PAGE_SIZE + 1) * BagQuery.PAGE_SIZE
        val visible = maxOf(limit, targetLimit).coerceAtMost(filtered.size)
        return buildList {
            add(BagRow.Header(header))
            if (index != null && snapshot.bagsLoaded && snapshot.bagError == null && total == 0) add(BagRow.Empty)
            for (i in 0 until visible) add(BagRow.Card(filtered[i]))
            if (visible < total) add(BagRow.LoadMore(visible, total))
        }
    }
}
