package cn.ogay.wta.feature.bag

import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import cn.ogay.wta.R
import cn.ogay.wta.app.MainViewModel
import cn.ogay.wta.core.media.ImageStore
import cn.ogay.wta.core.model.ChestPanelState
import cn.ogay.wta.core.model.PresetEntry
import cn.ogay.wta.core.ui.RemoteImageLoader
import cn.ogay.wta.databinding.PageBagBinding
import cn.ogay.wta.feature.common.ChestRewardDialog
import cn.ogay.wta.feature.common.CollectionItemDialog
import cn.ogay.wta.feature.common.PresetActionDialog
import cn.ogay.wta.feature.common.TappoConfirmDialog
import cn.ogay.wta.feature.common.observeVisiblePage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Owns the bag RecyclerView, its dynamic preset grid and the item/preset
 * dialogs. Rows are only submitted through the adapter; no page-level
 * removeAllViews is used.
 */
class BagPageController(
    private val activity: AppCompatActivity,
    private val binding: PageBagBinding,
    private val viewModel: MainViewModel,
    imageStore: ImageStore,
    visible: Flow<Boolean>,
    private val chestSnapshot: () -> ChestPanelState = { ChestPanelState.initial() },
    private val chestEvents: Flow<Any?> = emptyFlow(),
    private val onEnsureChestClock: suspend (Boolean) -> Unit = {},
    private val autoOpenChest: Flow<Boolean> = flowOf(false),
) {
    private val scope = activity.lifecycleScope
    private val imageLoader = RemoteImageLoader(imageStore, scope)
    private val chestState = MutableStateFlow(chestSnapshot())
    private val autoOpenState = MutableStateFlow(false)
    private val chestRewardDialog = ChestRewardDialog(
        activity = activity,
        imageLoader = imageLoader,
        onDismissed = viewModel::dismissChestReward,
    )
    private val itemDialog = CollectionItemDialog(
        activity = activity,
        imageLoader = imageLoader,
        onUse = viewModel::useItem,
        onViewed = viewModel::markRead,
        onToggleFavorite = viewModel::toggleFavorite,
    )
    private val presetActionDialog = PresetActionDialog(activity)
    private val confirmDialog = TappoConfirmDialog(activity)
    private var pendingSlot: Int? = null
    private val adapter = BagAdapter(
        imageStore = imageStore,
        scope = scope,
        imageRequestPx = activity.resources.getDimensionPixelSize(R.dimen.collection_image_request),
        onQuery = viewModel::showBag,
        onRetry = viewModel::retrySync,
        onLoadMore = { shown -> viewModel.showBag(viewModel.bagQuery.value.more(shown)) },
        onSavePreset = viewModel::saveCurrentPreset,
        onPresetClick = ::showPresetDialog,
        onItemClick = itemDialog::show,
        onToggleFavorite = viewModel::toggleFavorite,
        onClearNew = { viewModel.markRead(null) },
        onUpdatePreset = viewModel::updatePreset,
        onSlotClick = ::openSlot,
        onRemoveEmote = viewModel::removeEmote,
        onSwapEmotes = viewModel::swapEmotes,
        chestState = chestState,
        autoOpenChest = autoOpenState,
        onOpenChest = viewModel::openChest,
        onRetryChestClock = {
            scope.launch {
                onEnsureChestClock(true)
                chestState.value = chestSnapshot()
            }
        },
    )

    init {
        adapter.stateRestorationPolicy = RecyclerView.Adapter.StateRestorationPolicy.PREVENT_WHEN_EMPTY
        binding.bagRecycler.layoutManager = GridLayoutManager(activity, 3).apply {
            spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
                override fun getSpanSize(position: Int): Int =
                    if (adapter.currentList.getOrNull(position) is BagRow.Card) 1 else 3
            }
        }
        binding.bagRecycler.adapter = adapter
        // Keep the live drag targets on screen during unrelated badge or filter updates.
        (binding.bagRecycler.itemAnimator as? androidx.recyclerview.widget.SimpleItemAnimator)?.supportsChangeAnimations = false
        activity.observeVisiblePage(visible) {
            try {
                kotlinx.coroutines.coroutineScope {
                    launch {
                        onEnsureChestClock(false)
                        chestState.value = chestSnapshot()
                    }
                    launch {
                        chestState.value = chestSnapshot()
                        chestEvents.collect {
                            chestState.value = chestSnapshot()
                        }
                    }
                    launch {
                        autoOpenChest.collect { autoOpenState.value = it }
                    }
                    launch {
                        chestState
                            .map { it.left.remainingMs > 0L || it.right.remainingMs > 0L }
                            .distinctUntilChanged()
                            .collectLatest { ticking ->
                                while (ticking) {
                                    delay(1_000L)
                                    chestState.value = chestSnapshot()
                                }
                            }
                    }
                    launch {
                        viewModel.chestReward.collect { reward ->
                            if (reward == null) {
                                chestRewardDialog.dismiss()
                            } else {
                                chestRewardDialog.show(reward, animate = viewModel.takeChestReveal(reward))
                            }
                        }
                    }
                    combine(
                        viewModel.profile, viewModel.catalogIndex, viewModel.collectionState,
                        viewModel.bagQuery, viewModel.selectedPresetId,
                    ) { profile, index, state, query, selected ->
                        BagRowBuilder.build(profile, index, state, query, selected)
                    }.flowOn(Dispatchers.Default).collect { rows -> adapter.submitList(rows, ::revealSlot) }
                }
            } finally {
                // A diff that commits after a tab change must not open the previous page's item dialog.
                pendingSlot = null
                chestRewardDialog.dismiss()
            }
        }
    }

    /** An empty plate opens all compatible options; an occupied one links to the exact item. */
    private fun openSlot(id: Int?) {
        pendingSlot = id
        val query = if (id == null) {
            BagQuery(BagCategory.EMOTE, scope = EmoteScope.AVAILABLE)
        } else {
            BagQuery(BagCategory.EMOTE, locateId = id)
        }
        viewModel.showBag(query)
        // Repeated taps on the same slot do not emit another identical StateFlow value.
        revealSlot()
    }

    /** Wait for ListAdapter's actual committed page before resolving the scroll position. */
    private fun revealSlot() {
        val id = pendingSlot ?: return
        if (!binding.root.isShown || activity.isFinishing ||
            !activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
        ) {
            pendingSlot = null
            return
        }
        val rows = adapter.currentList
        val header = (rows.firstOrNull() as? BagRow.Header)?.model ?: return
        if (header.query != viewModel.bagQuery.value || !header.bagsLoaded || header.index == null) return
        pendingSlot = null
        if (header.query.locateId != id) return
        val position = rows.indexOfFirst { it is BagRow.Card && it.model.assetId == id }
        val card = rows.getOrNull(position) as? BagRow.Card
        if (card == null) {
            viewModel.postMessage(activity.getString(R.string.bag_slot_missing))
            return
        }
        val manager = binding.bagRecycler.layoutManager as GridLayoutManager
        manager.scrollToPositionWithOffset(position, 0)
        itemDialog.show(card.model)
    }

    private fun showPresetDialog(preset: PresetEntry) {
        val index = viewModel.catalogIndex.value
        val character = index?.character(preset.characterAssetId)?.displayName
            ?: preset.characterAssetName.takeIf { it.isNotBlank() }
        val accessory = index?.accessory(preset.accessoryAssetId)?.displayName
            ?: preset.accessoryAssetName.takeIf { it.isNotBlank() }
        val subtitle = listOfNotNull(character, accessory).joinToString(" · ")
            .ifBlank { activity.getString(R.string.preset_unknown, preset.presetId) }
        presetActionDialog.show(
            subtitle = subtitle,
            onApply = { viewModel.applyPreset(preset) },
            onUpdate = { viewModel.updatePreset(preset.presetId) },
            onDelete = { confirmDeletePreset(preset) },
        )
    }

    private fun confirmDeletePreset(preset: PresetEntry) {
        confirmDialog.show(
            title = activity.getString(R.string.preset_delete_title),
            message = activity.getString(R.string.preset_delete_message),
            confirmLabel = activity.getString(R.string.preset_delete_confirm),
            danger = true,
            onConfirm = { viewModel.deletePreset(preset.presetId) },
        )
    }
}
