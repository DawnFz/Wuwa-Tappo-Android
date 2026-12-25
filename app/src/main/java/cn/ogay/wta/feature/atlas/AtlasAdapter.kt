package cn.ogay.wta.feature.atlas

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import cn.ogay.wta.R
import cn.ogay.wta.core.media.ImageStore
import cn.ogay.wta.core.model.CollectionCardModel
import cn.ogay.wta.core.model.Rarity
import cn.ogay.wta.core.ui.RemoteImageLoader
import cn.ogay.wta.databinding.ItemAtlasHeaderBinding
import cn.ogay.wta.databinding.ItemAtlasSectionBinding
import cn.ogay.wta.databinding.ItemEmptyStateBinding
import cn.ogay.wta.databinding.ItemLoadMoreBinding
import cn.ogay.wta.feature.common.CollectionCardViewHolder
import cn.ogay.wta.feature.common.CollectionFilterChips
import cn.ogay.wta.feature.common.CollectionLabels
import cn.ogay.wta.feature.common.bindFilterToggle
import kotlinx.coroutines.CoroutineScope

/**
 * Atlas list: filterable header, collapsible rarity sections, 3-column cards and
 * a load-more footer. Cards and controls are rebuilt to match the original
 * Tappo visual language.
 */
class AtlasAdapter(
    imageStore: ImageStore,
    scope: CoroutineScope,
    private val imageRequestPx: Int,
    private val onCategorySelected: (AtlasCategory) -> Unit,
    private val onFilter: (AtlasFilterState) -> Unit,
    private val onToggleRarity: (Rarity) -> Unit,
    private val onLoadMore: () -> Unit,
    private val onItemClick: (CollectionCardModel) -> Unit,
    private val onToggleFavorite: (CollectionCardModel) -> Unit,
) : ListAdapter<AtlasRow, RecyclerView.ViewHolder>(DIFF) {
    private val imageLoader = RemoteImageLoader(imageStore, scope)

    override fun getItemViewType(position: Int): Int = when (requireNotNull(getItem(position))) {
        is AtlasRow.Header -> TYPE_HEADER
        is AtlasRow.Section -> TYPE_SECTION
        is AtlasRow.Card -> TYPE_CARD
        is AtlasRow.LoadMore -> TYPE_LOAD_MORE
        is AtlasRow.Empty -> TYPE_EMPTY
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return when (viewType) {
            TYPE_HEADER -> HeaderHolder(ItemAtlasHeaderBinding.inflate(inflater, parent, false))
            TYPE_SECTION -> SectionHolder(ItemAtlasSectionBinding.inflate(inflater, parent, false))
            TYPE_CARD -> CollectionCardViewHolder(
                parent.context,
                imageLoader,
                imageRequestPx,
            )

            TYPE_LOAD_MORE -> LoadMoreHolder(ItemLoadMoreBinding.inflate(inflater, parent, false))
            else -> EmptyHolder(ItemEmptyStateBinding.inflate(inflater, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val row = requireNotNull(getItem(position))) {
            is AtlasRow.Header -> (holder as HeaderHolder).bind(row.model)
            is AtlasRow.Section -> (holder as SectionHolder).bind(row)
            is AtlasRow.Card -> (holder as CollectionCardViewHolder).bind(row.model, onItemClick, onToggleFavorite)
            is AtlasRow.LoadMore -> (holder as LoadMoreHolder).bind(row)
            is AtlasRow.Empty -> (holder as EmptyHolder).bind(row)
        }
    }

    /** Release pooled photos without disturbing cached holders that will not be rebound. */
    override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
        if (holder is CollectionCardViewHolder) holder.recycle()
        super.onViewRecycled(holder)
    }

    private inner class HeaderHolder(
        private val binding: ItemAtlasHeaderBinding,
    ) : RecyclerView.ViewHolder(binding.root) {
        private val context = binding.root.context
        private val chips = CollectionFilterChips(binding.atlasFilterRole, binding.atlasFilterSeries, binding.atlasFilterRarity)

        init {
            binding.atlasCategoryToggle.setItems(
                listOf(
                    context.getString(R.string.atlas_category_all),
                    context.getString(R.string.bag_category_character),
                    context.getString(R.string.bag_category_accessory),
                    context.getString(R.string.bag_category_emote),
                ),
                selectedIndex = 0,
            ) { index ->
                AtlasCategory.entries.getOrNull(index)?.let(onCategorySelected)
            }
        }

        /** Keep the progress label independent of how many cards have been expanded. */
        fun bind(model: AtlasHeaderModel) = with(binding) {
            val filters = model.filters
            atlasCategoryToggle.select(filters.category.ordinal)
            atlasBagNotice.isVisible = model.bagNotice
            atlasMissingOnly.isEnabled = model.ownedCount != null
            atlasMissingOnly.alpha = if (atlasMissingOnly.isEnabled) 1f else 0.5f
            atlasMissingOnly.bindFilterToggle(filters.missingOnly) {
                onFilter(filters.copy(missingOnly = !filters.missingOnly).firstPage())
            }
            chips.bind(
                model.options, filters.roleId, filters.seriesCode, filters.rarity,
                onRole = { onFilter(filters.copy(roleId = it).firstPage()) },
                onSeries = { onFilter(filters.copy(seriesCode = it).firstPage()) },
                onRarity = { onFilter(filters.copy(rarity = it).firstPage()) },
            )
            atlasFilters.isVisible = atlasFilterRole.isVisible || atlasFilterSeries.isVisible || atlasFilterRarity.isVisible
            atlasActiveFilters.isVisible = filters.hasActiveFilters
            atlasFilterSummary.text = summary(model)
            atlasClearFilters.setOnClickListener { onFilter(filters.cleared()) }
            atlasResultCount.text = root.context.progress(model.ownedCount, model.totalCount)
        }

        /** Keep complete labels readable when a long chip label is ellipsized. */
        private fun summary(model: AtlasHeaderModel): String {
            val filters = model.filters
            val parts = buildList {
                filterLabel(R.string.atlas_filter_role, model.options.roles, filters.roleId)?.let(::add)
                filterLabel(R.string.atlas_filter_series, model.options.series, filters.seriesCode)?.let(::add)
                filters.rarity?.let { add(context.getString(CollectionLabels.rarityLabelRes(it))) }
                if (filters.missingOnly) {
                    add(if (model.ownedCount == null) context.getString(R.string.atlas_missing_only)
                        else context.getString(R.string.atlas_missing_count, model.filteredCount))
                }
            }
            val labels = parts.joinToString(context.getString(R.string.atlas_filter_separator))
            return context.getString(R.string.atlas_filter_summary, labels)
        }

        /** Fall back to the selected key if an updated catalog removed its label. */
        private fun <T : Any> filterLabel(title: Int, choices: List<Pair<T, String>>, key: T?): String? {
            if (key == null) return null
            val name = choices.firstOrNull { it.first == key }?.second ?: key.toString()
            return context.getString(R.string.atlas_filter_active, context.getString(title), name)
        }
    }

    private inner class SectionHolder(
        private val binding: ItemAtlasSectionBinding,
    ) : RecyclerView.ViewHolder(binding.root) {
        fun bind(row: AtlasRow.Section) {
            val context = binding.root.context
            val label = context.getString(CollectionLabels.rarityLabelRes(row.rarity))
            binding.atlasSectionArrow.rotation = when {
                !row.collapsed -> 0f
                binding.root.layoutDirection == View.LAYOUT_DIRECTION_RTL -> 90f
                else -> -90f
            }
            binding.atlasSectionTitle.text = label
            binding.atlasSectionCount.text = context.progress(row.ownedCount, row.count)
            binding.root.stateDescription = context.getString(
                if (row.collapsed) R.string.atlas_state_collapsed else R.string.atlas_state_expanded,
            )
            binding.root.contentDescription = context.getString(
                R.string.atlas_section_description,
                label,
                binding.atlasSectionCount.text,
            )
            binding.root.setOnClickListener { onToggleRarity(row.rarity) }
        }
    }

    private inner class LoadMoreHolder(
        private val binding: ItemLoadMoreBinding,
    ) : RecyclerView.ViewHolder(binding.root) {
        fun bind(row: AtlasRow.LoadMore) {
            binding.loadMoreButton.text = binding.root.context.getString(
                R.string.atlas_load_more,
                row.visibleCount,
                row.totalCount,
            )
            binding.loadMoreButton.setOnClickListener { onLoadMore() }
        }
    }

    private class EmptyHolder(
        private val binding: ItemEmptyStateBinding,
    ) : RecyclerView.ViewHolder(binding.root) {
        /** Do not claim completion when the query simply matches nothing. */
        fun bind(row: AtlasRow.Empty) {
            binding.emptyStateText.setText(if (row.complete) R.string.atlas_complete else R.string.atlas_empty)
        }
    }

    private companion object {
        /** Never turn an uninitialized bag into a false zero. */
        fun Context.progress(owned: Int?, total: Int): String = if (owned == null) {
            getString(R.string.atlas_progress_pending, total)
        } else {
            getString(R.string.atlas_section_count, owned, total)
        }

        const val TYPE_HEADER = 0
        const val TYPE_SECTION = 1
        const val TYPE_CARD = 2
        const val TYPE_LOAD_MORE = 3
        const val TYPE_EMPTY = 4

        val DIFF = object : DiffUtil.ItemCallback<AtlasRow>() {
            override fun areItemsTheSame(oldItem: AtlasRow, newItem: AtlasRow): Boolean = when {
                oldItem is AtlasRow.Header && newItem is AtlasRow.Header -> true
                oldItem is AtlasRow.Section && newItem is AtlasRow.Section ->
                    oldItem.rarity == newItem.rarity

                oldItem is AtlasRow.Card && newItem is AtlasRow.Card ->
                    oldItem.model.assetId == newItem.model.assetId && oldItem.model.type == newItem.model.type

                oldItem is AtlasRow.LoadMore && newItem is AtlasRow.LoadMore -> true
                oldItem is AtlasRow.Empty && newItem is AtlasRow.Empty -> true
                else -> false
            }

            override fun areContentsTheSame(oldItem: AtlasRow, newItem: AtlasRow): Boolean = oldItem == newItem
        }
    }
}
