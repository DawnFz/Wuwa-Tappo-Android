package cn.ogay.wta.feature.bag

import android.graphics.Bitmap
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.view.doOnLayout
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import cn.ogay.wta.R
import cn.ogay.wta.core.data.ChestRules
import cn.ogay.wta.core.data.PresetRules
import cn.ogay.wta.core.media.ImageStore
import cn.ogay.wta.core.model.CatalogIndex
import cn.ogay.wta.core.model.ChestPanelState
import cn.ogay.wta.core.model.ChestPlace
import cn.ogay.wta.core.model.ChestSlotSnapshot
import cn.ogay.wta.core.model.CollectionCardModel
import cn.ogay.wta.core.model.PresetEntry
import cn.ogay.wta.core.ui.RemoteImageLoader
import cn.ogay.wta.databinding.ItemBagHeaderBinding
import cn.ogay.wta.databinding.ItemEmptyStateBinding
import cn.ogay.wta.databinding.ItemLoadMoreBinding
import cn.ogay.wta.feature.common.CollectionCardViewHolder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import java.text.NumberFormat
import java.util.Locale

/**
 * Single RecyclerView adapter with header, 3-column cards, empty state and a
 * load-more footer. The header now follows the original bag design: outfit
 * stage, a scrolling preset grid and the segmented category control.
 */
class BagAdapter(
    private val imageStore: ImageStore,
    private val scope: CoroutineScope,
    private val imageRequestPx: Int,
    private val onQuery: (BagQuery) -> Unit,
    private val onRetry: () -> Unit,
    private val onLoadMore: (Int) -> Unit,
    private val onSavePreset: () -> Unit,
    private val onPresetClick: (PresetEntry) -> Unit,
    private val onItemClick: (CollectionCardModel) -> Unit,
    private val onToggleFavorite: (CollectionCardModel) -> Unit,
    private val onClearNew: () -> Unit,
    private val onUpdatePreset: (Int) -> Unit,
    private val onSlotClick: (Int?) -> Unit,
    private val onRemoveEmote: (Int) -> Unit,
    private val onSwapEmotes: (Int, Int) -> Unit,
    private val chestState: StateFlow<ChestPanelState>,
    private val autoOpenChest: StateFlow<Boolean>,
    private val onOpenChest: (ChestPlace) -> Unit,
    private val onRetryChestClock: () -> Unit,
) : ListAdapter<BagRow, RecyclerView.ViewHolder>(DIFF) {
    private val imageLoader = RemoteImageLoader(imageStore, scope)
    private var presetScrollY = 0

    override fun getItemViewType(position: Int): Int = when (requireNotNull(getItem(position))) {
        is BagRow.Header -> TYPE_HEADER
        is BagRow.Card -> TYPE_CARD
        is BagRow.LoadMore -> TYPE_LOAD_MORE
        BagRow.Empty -> TYPE_EMPTY
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return when (viewType) {
            TYPE_HEADER -> HeaderHolder(ItemBagHeaderBinding.inflate(inflater, parent, false))
            TYPE_CARD -> CollectionCardViewHolder(
                context = parent.context,
                imageLoader = imageLoader,
                imageRequestPx = imageRequestPx,
            )

            TYPE_LOAD_MORE -> LoadMoreHolder(ItemLoadMoreBinding.inflate(inflater, parent, false))
            else -> EmptyHolder(ItemEmptyStateBinding.inflate(inflater, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val row = requireNotNull(getItem(position))) {
            is BagRow.Header -> (holder as HeaderHolder).bind(row.model)
            is BagRow.Card -> (holder as CollectionCardViewHolder).bind(row.model, onItemClick, onToggleFavorite)
            is BagRow.LoadMore -> (holder as LoadMoreHolder).bind(row)
            BagRow.Empty -> (holder as EmptyHolder).bind()
        }
    }

    override fun onViewAttachedToWindow(holder: RecyclerView.ViewHolder) {
        super.onViewAttachedToWindow(holder)
        if (holder is HeaderHolder) holder.startChestUpdates()
    }

    override fun onViewDetachedFromWindow(holder: RecyclerView.ViewHolder) {
        if (holder is HeaderHolder) holder.stopChestUpdates()
        super.onViewDetachedFromWindow(holder)
    }

    override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
        when (holder) {
            is HeaderHolder -> holder.recycle()
            is CollectionCardViewHolder -> holder.recycle()
        }
        super.onViewRecycled(holder)
    }

    inner class HeaderHolder(
        private val binding: ItemBagHeaderBinding,
    ) : RecyclerView.ViewHolder(binding.root) {
        private val context = binding.root.context
        private val filters = BagFilterBar(binding, onQuery)
        private val presetViews = ArrayList<PresetIconView>(PresetRules.LIMIT)
        private var bound: BagHeaderModel? = null
        private var previewJob: Job? = null
        private var chestJob: Job? = null
        private var previewGeneration = 0
        private val numberFormat = NumberFormat.getIntegerInstance(Locale.US)

        init {
            binding.bagCategoryToggle.setItems(
                listOf(
                    context.getString(R.string.bag_category_recent),
                    context.getString(R.string.bag_category_character),
                    context.getString(R.string.bag_category_accessory),
                    context.getString(R.string.bag_category_emote),
                ),
                selectedIndex = 0,
            ) { index ->
                val category = BagCategory.entries.getOrNull(index)
                if (category != null) bound?.query?.forCategory(category)?.let(onQuery)
            }
            binding.bagClearNew.setOnClickListener { onClearNew() }
            binding.bagRetryButton.setOnClickListener { onRetry() }
            binding.bagChestBar.chestLeftSlot.setOnClickListener { onChestSlotClick(ChestPlace.LEFT) }
            binding.bagChestBar.chestRightSlot.setOnClickListener { onChestSlotClick(ChestPlace.RIGHT) }
        }

        private fun onChestSlotClick(place: ChestPlace) {
            val state = chestState.value
            if (!state.clockReady) {
                if (!state.clockSyncing) onRetryChestClock()
                return
            }
            onOpenChest(place)
        }

        fun startChestUpdates() {
            if (chestJob?.isActive == true) return
            chestJob = scope.launch {
                combine(chestState, autoOpenChest) { state, autoOpen -> state to autoOpen }
                    .collect { (state, autoOpen) -> bindChestBar(state, autoOpen) }
            }
        }

        fun stopChestUpdates() {
            chestJob?.cancel()
            chestJob = null
        }

        private fun bindChestBar(state: ChestPanelState, autoOpen: Boolean) {
            val costLabel = numberFormat.format(ChestRules.COST)
            val bar = binding.bagChestBar
            bar.chestTitleText.setText(if (autoOpen) R.string.chest_title_auto else R.string.chest_title)
            bar.chestBalanceText.text = state.availableClicks?.let {
                context.getString(R.string.chest_balance, numberFormat.format(it), costLabel)
            } ?: context.getString(R.string.chest_balance_unknown, costLabel)
            bindChestSlot(state, state.left, bar.chestLeftSlot, bar.chestLeftStatus)
            bindChestSlot(state, state.right, bar.chestRightSlot, bar.chestRightStatus)
        }

        private fun bindChestSlot(
            state: ChestPanelState,
            slot: ChestSlotSnapshot,
            slotView: ChestSlotView,
            statusView: android.widget.TextView,
        ) {
            val available = state.availableClicks
            statusView.text = when {
                !state.clockReady && state.clockSyncing -> context.getString(R.string.chest_status_syncing)
                !state.clockReady -> context.getString(R.string.chest_status_unsynced)
                slot.opening -> context.getString(R.string.chest_status_opening)
                !slot.ready -> context.getString(R.string.chest_status_cooldown, slot.countdownText)
                available != null && available < ChestRules.COST ->
                    context.getString(R.string.chest_status_need_clicks, numberFormat.format(ChestRules.COST - available))
                else -> context.getString(R.string.chest_status_ready)
            }
            val inCooldown = !slot.ready && slot.progress > 0f
            slotView.isEnabled = !slot.opening && (slot.canOpen || (!state.clockReady && !state.clockSyncing))
            slotView.alpha = if (slot.canOpen || slot.opening || inCooldown) 1f else 0.78f
            slotView.bindState(
                ready = slot.ready,
                canOpen = slot.canOpen,
                opening = slot.opening,
                remainingProgress = slot.progress,
            )
        }

        fun bind(model: BagHeaderModel) {
            val index = model.index
            val errorLines = buildList {
                model.bagError?.let { add(context.getString(R.string.bag_error_bag, it.displayText())) }
                model.presetError?.let { add(context.getString(R.string.bag_error_presets, it.displayText())) }
            }
            binding.bagErrorBanner.isVisible = errorLines.isNotEmpty()
            binding.bagErrorText.text = errorLines.joinToString("\n")

            val showLoading = model.refreshing ||
                (!model.bagsLoaded && model.bagError == null && index != null)
            binding.bagLoadingRow.isVisible = showLoading
            binding.bagRetryButton.isEnabled = !model.refreshing

            val old = bound
            bound = model
            if (old == null || old.index !== index || old.profile != model.profile || old.refreshing && !model.refreshing) {
                bindPreview(model, index)
            }
            if (old == null || old.index !== index || old.presets != model.presets ||
                old.selectedPresetId != model.selectedPresetId || old.modified != model.modified ||
                old.canCreatePreset != model.canCreatePreset
            ) {
                bindPresets(model, index)
            }
            if (old == null) {
                binding.bagPresetGrid.doOnLayout { it.scrollTo(0, presetScrollY) }
            }
            binding.bagCategoryToggle.select(model.query.category.ordinal)
            filters.bind(model)
            binding.bagCountText.text = if (index != null && model.bagsLoaded) {
                context.getString(R.string.bag_count, model.filteredCount)
            } else {
                ""
            }
            bindChestBar(chestState.value, autoOpenChest.value)
        }

        /** A pooled header must not pin previews or apply images from an earlier inventory. */
        fun recycle() {
            presetScrollY = binding.bagPresetGrid.scrollY
            bound = null
            stopChestUpdates()
            cancelLoad()
            binding.outfitPreview.clearOutfit()
            presetViews.forEach(PresetIconView::recycle)
        }

        /** Discard a late image response without invalidating the newly bound query. */
        private fun cancelLoad() {
            previewJob?.cancel()
            previewJob = null
            previewGeneration++
        }

        private fun bindPreview(model: BagHeaderModel, index: CatalogIndex?) {
            val profile = model.profile
            val characterId = profile?.character?.id ?: 0
            val accessoryId = profile?.accessory?.id ?: 0
            val characterName = index?.character(characterId)?.displayName?.takeIf { it.isNotBlank() }
                ?: profile?.character?.name?.takeIf { it.isNotBlank() }
                ?: context.getString(R.string.bag_no_character)
            val accessoryName = index?.accessory(accessoryId)?.displayName?.takeIf { it.isNotBlank() }
                ?: profile?.accessory?.name?.takeIf { it.isNotBlank() }
                ?: context.getString(R.string.bag_no_accessory)
            val ids = binding.outfitPreview.bindSlots(
                profile.takeIf { index != null }, index?.character(characterId)?.image,
                onSlotClick, onRemoveEmote, onSwapEmotes,
            )
            val summary = context.getString(
                R.string.bag_outfit_summary,
                characterName,
                accessoryName,
                ids.size,
            )
            binding.outfitPreview.contentDescription = summary

            cancelLoad()
            if (profile == null || index == null) {
                binding.outfitPreview.clearOutfit()
                return
            }

            val generation = previewGeneration
            val characterUrl = index.character(characterId)?.image?.url
                ?: index.character(characterId)?.thumbnail?.url
            val accessoryUrl = index.accessory(accessoryId)?.image?.url
            val resources = binding.root.resources
            val characterSize = resources.getDimensionPixelSize(R.dimen.preview_character_request)
            val accessorySize = resources.getDimensionPixelSize(R.dimen.preview_accessory_request)
            val emoteSize = resources.getDimensionPixelSize(R.dimen.preview_emote_request)

            previewJob = scope.launch {
                val loaded = coroutineScope {
                    val character = async {
                        characterUrl?.let { imageStore.load(it, characterSize, characterSize) }
                    }
                    val accessory = async {
                        accessoryUrl?.let { imageStore.load(it, accessorySize, accessorySize) }
                    }
                    val emoteJobs = ids.map { id ->
                        async {
                            val url = index.emote(id)?.image?.url
                            url?.let { imageStore.load(it, emoteSize, emoteSize) }
                        }
                    }
                    OutfitBitmaps(
                        character = character.await(),
                        accessory = accessory.await(),
                        emotes = emoteJobs.map { it.await() },
                    )
                }
                if (generation == previewGeneration) {
                    binding.outfitPreview.setOutfit(
                        loaded.character,
                        loaded.accessory,
                        loaded.emotes,
                        ids.size,
                    )
                }
            }
        }

        /** Grow once to the largest visible grid; never remove and recreate the header. */
        private fun bindPresets(model: BagHeaderModel, index: CatalogIndex?) {
            while (presetViews.size < model.slotCount) {
                val plate = PresetIconView(context)
                binding.bagPresetGrid.addPlate(plate)
                presetViews += plate
            }
            val request = context.resources.getDimensionPixelSize(R.dimen.preset_image_request)
            presetViews.forEachIndexed { slot, view ->
                val preset = model.presets.getOrNull(slot)
                view.isVisible = slot < model.slotCount
                view.isEnabled = preset != null || model.canCreatePreset
                view.alpha = if (view.isEnabled) 1f else 0.5f
                view.bind(
                    preset, index, imageLoader, request,
                    selected = preset?.presetId == model.selectedPresetId,
                    modified = model.modified,
                )
                if (preset == null) {
                    view.contentDescription = context.getString(R.string.bag_preset_empty_slot, slot + 1)
                    view.setOnClickListener { onSavePreset() }
                } else {
                    val name = index?.character(preset.characterAssetId)?.displayName?.takeIf { it.isNotBlank() }
                        ?: preset.characterAssetName.ifBlank { context.getString(R.string.preset_unknown, preset.presetId) }
                    view.contentDescription = context.getString(R.string.bag_preset_slot, slot + 1, name)
                    view.setOnClickListener { onPresetClick(preset) }
                }
            }
            bindPresetStatus(model)
        }

        /** Present the slot number to the user, but send its stable id to the server. */
        private fun bindPresetStatus(model: BagHeaderModel) {
            val id = model.selectedPresetId
            val number = model.presets.indexOfFirst { it.presetId == id } + 1
            binding.bagPresetTitle.text = context.getString(
                R.string.bag_preset_count, context.getString(R.string.bag_my_presets), model.presets.size, PresetRules.LIMIT,
            )
            binding.bagPresetHint.text = when {
                model.modified -> context.getString(R.string.bag_preset_modified, number)
                id != null -> context.getString(R.string.bag_preset_active, number)
                model.presets.size >= PresetRules.LIMIT -> context.getString(R.string.bag_preset_full)
                else -> context.getString(R.string.bag_preset_hint)
            }
            binding.bagUpdatePreset.isVisible = id != null && model.modified
            binding.bagUpdatePreset.text = context.getString(R.string.bag_update_preset, number)
            binding.bagUpdatePreset.setOnClickListener { if (id != null) onUpdatePreset(id) }
        }
    }

    private inner class LoadMoreHolder(
        private val binding: ItemLoadMoreBinding,
    ) : RecyclerView.ViewHolder(binding.root) {
        fun bind(row: BagRow.LoadMore) {
            binding.loadMoreButton.text = binding.root.context.getString(
                R.string.bag_load_more,
                row.visibleCount,
                row.totalCount,
            )
            binding.loadMoreButton.setOnClickListener { onLoadMore(row.visibleCount) }
        }
    }

    private class EmptyHolder(
        private val binding: ItemEmptyStateBinding,
    ) : RecyclerView.ViewHolder(binding.root) {
        fun bind() {
            binding.emptyStateText.setText(R.string.bag_empty)
        }
    }

    private data class OutfitBitmaps(
        val character: Bitmap?,
        val accessory: Bitmap?,
        val emotes: List<Bitmap?>,
    )

    private companion object {
        const val TYPE_HEADER = 0
        const val TYPE_CARD = 1
        const val TYPE_LOAD_MORE = 2
        const val TYPE_EMPTY = 3

        val DIFF = object : DiffUtil.ItemCallback<BagRow>() {
            override fun areItemsTheSame(oldItem: BagRow, newItem: BagRow): Boolean = when {
                oldItem is BagRow.Header && newItem is BagRow.Header -> true
                oldItem is BagRow.Card && newItem is BagRow.Card ->
                    oldItem.model.assetId == newItem.model.assetId && oldItem.model.type == newItem.model.type

                oldItem is BagRow.LoadMore && newItem is BagRow.LoadMore -> true
                oldItem is BagRow.Empty && newItem is BagRow.Empty -> true
                else -> false
            }

            override fun areContentsTheSame(oldItem: BagRow, newItem: BagRow): Boolean = oldItem == newItem
        }
    }
}
