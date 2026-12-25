package cn.ogay.wta.feature.synthesis

import android.widget.LinearLayout
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import cn.ogay.wta.R
import cn.ogay.wta.app.MainViewModel
import cn.ogay.wta.core.data.CollectionState
import cn.ogay.wta.core.data.SynthesisDraft
import cn.ogay.wta.core.data.SynthesisMaterial
import cn.ogay.wta.core.data.SynthesisMode
import cn.ogay.wta.core.data.SynthesisRules
import cn.ogay.wta.core.media.ImageStore
import cn.ogay.wta.core.model.AssetType
import cn.ogay.wta.core.model.CatalogIndex
import cn.ogay.wta.core.model.CollectionCardModel
import cn.ogay.wta.core.model.Rarity
import cn.ogay.wta.core.ui.RemoteImageLoader
import cn.ogay.wta.databinding.PageSynthesisBinding
import cn.ogay.wta.feature.common.CollectionLabels
import cn.ogay.wta.feature.common.observeVisiblePage
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine

/**
 * Synthesis page rebuilt after the original 10-slot panel: material slots,
 * per-copy picker, one-click auto selection, refresh, redeem code entry and a
 * result tile inside the original ring stage. The draft and writes live in MainViewModel.
 */
class SynthesisPageController(
    private val activity: AppCompatActivity,
    private val binding: PageSynthesisBinding,
    private val viewModel: MainViewModel,
    private val imageStore: ImageStore,
    visible: Flow<Boolean>,
) {
    private val imageLoader = RemoteImageLoader(imageStore, activity.lifecycleScope)
    private val slots = ArrayList<SynthesisSlotView>(MAX_SLOTS)
    private val draft get() = viewModel.synthesisDraft
    private val running get() = viewModel.synthesisRunning.value
    private val inventory get() = viewModel.collectionState.value.forProfile(viewModel.profile.value)
    private val pickerTypes = listOf(AssetType.CHARACTER_SKIN, AssetType.ACCESSORY, AssetType.EMOTE)
    private val pickerRarities = listOf(Rarity.COMMON, Rarity.UNCOMMON, Rarity.RARE, Rarity.EPIC)
    private var picker: MaterialPickerDialog? = null

    init {
        buildSlots()
        bindActions()
        activity.observeVisiblePage(visible) {
            try {
                combine(
                    viewModel.catalogIndex, viewModel.collectionState, viewModel.profile,
                    viewModel.synthesisRunning, viewModel.synthesisResult,
                ) { _, _, _, _, _ -> Unit }.collect { render() }
            } finally {
                closePicker()
                binding.synthesisReveal.stop()
            }
        }
    }

    /** UI callbacks always operate on the newest draft rather than a captured list of ids. */
    private fun bindActions() = with(binding) {
        synthesisModeToggle.setItems(
            listOf(activity.getString(R.string.synthesis_mode_upgrade), activity.getString(R.string.synthesis_mode_same)),
            if (draft.mode == SynthesisMode.UPGRADE) 0 else 1,
        ) { index ->
            val next = if (index == 0) SynthesisMode.UPGRADE else SynthesisMode.SAME_LEVEL
            if (!running && next != draft.mode) {
                closePicker()
                render(draft.copy(mode = next, selected = emptyList()))
            }
        }
        synthesisProtectionRow.setOnClickListener { synthesisProtectFavorites.performClick() }
        synthesisProtectFavorites.setOnClickListener {
            val previous = draft.selected.size
            render(draft.copy(protectFavorites = synthesisProtectFavorites.isChecked))
            if (draft.protectFavorites && draft.selected.size < previous) {
                viewModel.postMessage(activity.getString(R.string.synthesis_protected_removed))
            }
        }
        synthesisAutoSelectButton.setOnClickListener { autoSelect() }
        synthesisStartButton.setOnClickListener {
            if (ready() && draft.selected.size == draft.mode.required) viewModel.synthesize()
        }
        synthesisRefreshButton.setOnClickListener { viewModel.refreshBags() }
        redeemButton.setOnClickListener { viewModel.redeem(redeemCodeInput.text?.toString().orEmpty()) }
    }

    /** Reuse all ten slots across both modes. */
    private fun buildSlots() {
        val horizontal = (3f * activity.resources.displayMetrics.density + 0.5f).toInt()
        for (index in 0 until MAX_SLOTS) {
            val slot = SynthesisSlotView(activity)
            val row = if (index < 5) binding.synthesisSlotRow1 else binding.synthesisSlotRow2
            val params = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                setMargins(horizontal, 0, horizontal, 0)
            }
            row.addView(slot, params)
            slot.setOnClickListener {
                if (running) return@setOnClickListener
                if (index < draft.selected.size) {
                    render(draft.copy(selected = draft.selected.toMutableList().apply { removeAt(index) }))
                } else if (ready()) {
                    openPicker()
                }
            }
            slots.add(slot)
        }
    }

    /** A successful bag read and usable catalog are prerequisites for both picking and consuming. */
    private fun ready(state: CollectionState = inventory): Boolean = !running && !state.refreshing &&
        !state.inventoryPending && state.bagsLoaded && state.bagError == null && viewModel.catalogIndex.value != null

    /** Reconcile before projecting any slot, including after returning from the bag or rotation. */
    private fun render(next: SynthesisDraft = draft) {
        viewModel.editSynthesis(next)
        val state = inventory
        val index = viewModel.catalogIndex.value
        val canPick = ready(state)
        renderSlots(state, index, canPick)
        renderActions(state, canPick)
        renderResult(state, index)
        if (canPick) picker?.refresh() else closePicker()
    }

    /** A positive material id stays occupied even when there is no artwork to download. */
    private fun renderSlots(state: CollectionState, index: CatalogIndex?, canPick: Boolean) {
        val required = draft.mode.required
        val px = activity.resources.getDimensionPixelSize(R.dimen.synthesis_slot_request)
        binding.synthesisSlotRow2.isVisible = required > 5
        slots.forEachIndexed { position, slot ->
            slot.isVisible = position < required
            if (!slot.isVisible) return@forEachIndexed
            val id = draft.selected.getOrNull(position)
            val bag = id?.let { state.bags.firstOrNull { bag -> bag.assetId == id } }
            val type = bag?.let { SynthesisRules.resolvedType(it, index) }
            val item = if (type != null) index?.item(type, bag.assetId) else null
            val name = item?.displayName?.takeIf { it.isNotBlank() }
                ?: bag?.assetName?.takeIf { it.isNotBlank() } ?: id?.let { "#$it" }
            slot.isEnabled = !running && (id != null || canPick)
            slot.bind(
                url = item?.thumbnail?.url ?: item?.image?.url,
                name = name,
                rarity = if (type != null) SynthesisRules.resolvedRarity(bag, index, type) else null,
                imageLoader = imageLoader,
                requestPx = px,
                slotIndex = position,
            )
        }
    }

    /** Keep refresh available when another consumption is unsafe. */
    private fun renderActions(state: CollectionState, canPick: Boolean) = with(binding) {
        val upgrade = draft.mode == SynthesisMode.UPGRADE
        val full = draft.selected.size == draft.mode.required
        synthesisModeToggle.select(if (upgrade) 0 else 1)
        synthesisDescription.setText(
            if (upgrade) R.string.synthesis_description_upgrade else R.string.synthesis_description_same,
        )
        synthesisDescription.alpha = if (running) 0.6f else 1f
        synthesisSelectedText.text = activity.getString(
            R.string.synthesis_selected_count, draft.selected.size, draft.mode.required,
        )
        synthesisSelectedText.setTextColor(activity.getColor(if (full) R.color.wuwa_online else R.color.wuwa_text_secondary))
        synthesisBagError.isVisible = state.bagError != null
        synthesisBagError.text = state.bagError?.let { activity.getString(R.string.synthesis_bag_error, it.displayText()) }
        synthesisModeToggle.isEnabled = !running
        synthesisProtectFavorites.isChecked = draft.protectFavorites
        synthesisProtectFavorites.isEnabled = !running
        synthesisProtectionRow.isEnabled = !running
        redeemButton.isEnabled = !running && !state.refreshing && !state.inventoryPending
        synthesisAutoSelectButton.isEnabled = canPick && !full
        synthesisStartButton.isEnabled = canPick && full
        synthesisStartButton.setText(if (running) R.string.synthesis_running else R.string.synthesis_start)
        synthesisRefreshButton.isEnabled = !running && !state.refreshing
    }

    /** Metadata can improve after a catalog refresh, but only a new confirmed write triggers motion. */
    private fun renderResult(state: CollectionState, index: CatalogIndex?) = with(binding) {
        synthesisStageRing.bindSynthesisArt(R.drawable.ui_synthesis)
        val result = viewModel.synthesisResult.value
        synthesisReward.isVisible = result != null
        if (result == null) {
            synthesisReveal.stop()
            synthesisStage.contentDescription = null
            imageLoader.bind(synthesisResultImage, null, 0, 0)
            return@with
        }
        val reward = result.reward(index, state.bags)
        synthesisResultFrame.bindSynthesisArt(R.drawable.ui_synthesis_result_frame)
        synthesisResultTile.bindSynthesisTile(reward.rarity)
        val px = activity.resources.getDimensionPixelSize(R.dimen.synthesis_result_request)
        imageLoader.bind(synthesisResultImage, reward.imageUrl, px, px)
        // The official result stage has no visible text; keep the name for accessibility only.
        val name = reward.name ?: activity.getString(R.string.synthesis_result_unknown, result.assetId)
        synthesisStage.contentDescription = activity.getString(
            R.string.synthesis_reward_description, name, activity.getString(CollectionLabels.rarityLabelRes(reward.rarity)),
        )
        if (viewModel.takeSynthesisReveal(result)) {
            root.smoothScrollTo(0, 0)
            synthesisReveal.play(synthesisReward, reward.rarity)
        }
    }

    /** Retain hand-picked copies when the same group has too few spares to finish. */
    private fun autoSelect() {
        if (!ready()) return
        val index = viewModel.catalogIndex.value ?: return
        val ids = SynthesisRules.autoSelect(inventory.bags, index, draft.mode.sameLevel, draft.selected, draft.protectFavorites)
        if (ids.size == draft.mode.required) {
            render(draft.copy(selected = ids))
            return
        }
        val message = when {
            draft.protectFavorites -> R.string.synthesis_protected_shortage
            draft.selected.isEmpty() -> R.string.synthesis_auto_select_empty
            else -> R.string.synthesis_group_insufficient
        }
        viewModel.postMessage(activity.getString(message))
    }

    /** Resume the material type already on the board instead of opening an unrelated first tab. */
    private fun openPicker() {
        if (picker != null) return
        val index = viewModel.catalogIndex.value ?: return
        val first = draft.selected.firstOrNull()
        val firstBag = inventory.bags.firstOrNull { it.assetId == first }
        val type = firstBag?.let { SynthesisRules.resolvedType(it, index) }
        picker = MaterialPickerDialog(
            activity = activity,
            imageStore = imageStore,
            required = draft.mode.required,
            protectFavorites = draft.protectFavorites,
            initialTypeIndex = pickerTypes.indexOf(type).coerceAtLeast(0),
            typeLabels = pickerTypes.map { activity.getString(CollectionLabels.typeLabelRes(it)) },
            rarityLabels = listOf(activity.getString(R.string.synthesis_picker_rarity_all)) +
                pickerRarities.map { activity.getString(CollectionLabels.rarityLabelRes(it)) },
            buildRows = ::buildPickerRows,
            selectedCount = { draft.selected.size },
            onAdd = ::addPickerMaterial,
            onDismissed = { closed -> if (picker === closed) picker = null },
        )
        picker?.show()
    }

    /** Recheck current inventory and draft constraints when a card is tapped. */
    private fun addPickerMaterial(id: Int) {
        val state = inventory
        if (!ready(state)) return
        val current = draft
        if (current.selected.size >= current.mode.required) return
        val index = viewModel.catalogIndex.value ?: return
        val candidates = state.bags.mapNotNull {
            SynthesisRules.material(it, index, current.mode.sameLevel, current.protectFavorites)
        }
        val material = candidates.firstOrNull { it.asset.assetId == id } ?: return
        val firstId = current.selected.firstOrNull()
        val first = candidates.firstOrNull { it.asset.assetId == firstId }
        if (first != null && !first.sameGroupAs(material)) return
        val selectedCopies = current.selected.count { it == id }
        if (selectedCopies >= material.usable) return
        render(current.copy(selected = current.selected + id))
    }

    /** A window must not survive the owning tab or activity. */
    private fun closePicker() {
        picker?.dismiss()
        picker = null
    }

    /** Sort resolved candidates once, never scan the entire bag from the sort comparator. */
    private fun buildPickerRows(typeIndex: Int, rarityIndex: Int): List<MaterialPickerRow> {
        val index = viewModel.catalogIndex.value ?: return emptyList()
        val type = pickerTypes.getOrNull(typeIndex) ?: return emptyList()
        val rarity = pickerRarities.getOrNull(rarityIndex - 1)
        val counts = draft.selected.groupingBy { it }.eachCount()
        val candidates = inventory.bags.mapNotNull {
            SynthesisRules.material(it, index, draft.mode.sameLevel, draft.protectFavorites)
        }
        val firstId = draft.selected.firstOrNull()
        val first = candidates.firstOrNull { it.asset.assetId == firstId }
        return candidates.filter { it.type == type && (rarity == null || it.rarity == rarity) }
            .sortedWith(compareBy<SynthesisMaterial> { it.rarity }.thenBy { it.asset.assetId })
            .map { material ->
                val sameGroup = first == null || first.sameGroupAs(material)
                pickerRow(material, index, counts[material.asset.assetId] ?: 0, sameGroup)
            }
    }

    /** Present exactly the usable surplus of each asset and label any unprotected stars. */
    private fun pickerRow(material: SynthesisMaterial, index: CatalogIndex, count: Int, sameGroup: Boolean): MaterialPickerRow {
        val bag = material.asset
        val item = index.item(material.type, bag.assetId)
        val name = item?.displayName?.takeIf { it.isNotBlank() }
            ?: bag.assetName.takeIf { it.isNotBlank() } ?: "#${bag.assetId}"
        val available = (material.usable - count).coerceAtLeast(0)
        return MaterialPickerRow(
            card = CollectionCardModel(
                assetId = bag.assetId,
                type = material.type,
                name = if (bag.favorite) activity.getString(R.string.synthesis_picker_favorite, name) else name,
                rarity = material.rarity,
                imageUrl = item?.thumbnail?.url ?: item?.image?.url,
                quantity = available,
                owned = true,
                favorite = bag.favorite,
                equipped = false,
            ),
            canAdd = sameGroup && available > 0 && draft.selected.size < draft.mode.required,
        )
    }

    private companion object {
        const val MAX_SLOTS = 10
    }
}
