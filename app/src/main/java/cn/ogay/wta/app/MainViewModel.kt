package cn.ogay.wta.app

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import cn.ogay.wta.core.data.AppInitializer
import cn.ogay.wta.core.data.AppearanceRepository
import cn.ogay.wta.core.data.CatalogRepository
import cn.ogay.wta.core.data.ChestRules
import cn.ogay.wta.core.data.CollectionRepository
import cn.ogay.wta.core.data.InitializationState
import cn.ogay.wta.core.data.OutfitRandomizer
import cn.ogay.wta.core.data.PresetRules
import cn.ogay.wta.core.data.SessionManager
import cn.ogay.wta.core.data.SessionState
import cn.ogay.wta.core.data.SynthesisDraft
import cn.ogay.wta.core.data.SynthesisRules
import cn.ogay.wta.core.data.writeOutcomeUnknown
import cn.ogay.wta.core.data.outfit
import cn.ogay.wta.core.model.AppearanceSelection
import cn.ogay.wta.core.model.AssetType
import cn.ogay.wta.core.model.ChestPlace
import cn.ogay.wta.core.model.ChestReward
import cn.ogay.wta.core.model.CollectionCardModel
import cn.ogay.wta.core.model.OutfitMode
import cn.ogay.wta.core.model.PresetEntry
import cn.ogay.wta.core.model.SynthesisResult
import cn.ogay.wta.core.network.ApiError
import cn.ogay.wta.core.network.ApiResult
import cn.ogay.wta.feature.atlas.AtlasFilterState
import cn.ogay.wta.feature.bag.BagQuery
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex

/**
 * Screen state and all user-triggered account mutations. Writes are guarded by
 * one tryLock so a double tap cannot enqueue duplicate server mutations;
 * repositories additionally serialize them with WriteGate.
 */
class MainViewModel(
    private val sessionManager: SessionManager,
    private val initializer: AppInitializer,
    catalogRepository: CatalogRepository,
    private val collectionRepository: CollectionRepository,
    private val appearanceRepository: AppearanceRepository,
    private val openChestAction: (suspend (ChestPlace) -> ApiResult<ChestReward>)? = null,
) : ViewModel() {
    val sessionState: StateFlow<SessionState> = sessionManager.state
    val profile = sessionManager.profile
    val catalogIndex = catalogRepository.index
    val collectionState = collectionRepository.state
    val initializationState: StateFlow<InitializationState> = initializer.state

    private val _atlasFilters = MutableStateFlow(AtlasFilterState())
    val atlasFilters = _atlasFilters.asStateFlow()
    private val _bagQuery = MutableStateFlow(BagQuery())
    val bagQuery = _bagQuery.asStateFlow()
    private val _selectedPresetId = MutableStateFlow<Int?>(null)
    val selectedPresetId = _selectedPresetId.asStateFlow()
    private val _pendingSwitch = MutableStateFlow<PendingSwitch?>(null)
    internal val pendingSwitch = _pendingSwitch.asStateFlow()

    internal var synthesisDraft = SynthesisDraft()
        private set
    private var pendingReveal: SynthesisResult? = null
    private val _synthesisResult = MutableStateFlow<SynthesisResult?>(null)
    val synthesisResult: StateFlow<SynthesisResult?> = _synthesisResult.asStateFlow()
    private val _synthesisRunning = MutableStateFlow(false)
    val synthesisRunning: StateFlow<Boolean> = _synthesisRunning.asStateFlow()
    private var pendingChestReveal: ChestReward? = null
    private val _chestReward = MutableStateFlow<ChestReward?>(null)
    val chestReward: StateFlow<ChestReward?> = _chestReward.asStateFlow()

    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val messages: SharedFlow<String> = _messages.asSharedFlow()

    /** Lets page controllers show the same in-app notice for local validation. */
    fun postMessage(message: String) {
        if (message.isNotBlank()) _messages.tryEmit(message)
    }

    private val actionMutex = Mutex()

    init {
        // Hidden tabs are not collecting. Retire the draft and any unplayed reward even there.
        viewModelScope.launch {
            profile.map { it?.id }.distinctUntilChanged().drop(1).collect {
                synthesisDraft = SynthesisDraft()
                clearSynthesisResult()
                dismissChestReward()
            }
        }
        if (sessionManager.state.value is SessionState.SignedIn) {
            viewModelScope.launch {
                // A new signed-in screen always starts with a clean collection
                // snapshot. The catalog is account-independent and stays cached;
                // this prevents seeing the previous account's bag and presets.
                collectionRepository.reset()
                initializer.reset()
                initializer.initialize()
            }
        }
    }

    fun retrySync() {
        viewModelScope.launch {
            initializer.retry()
        }
    }

    fun logout() {
        viewModelScope.launch {
            sessionManager.logout()
        }
    }

    /** Retain the exact atlas query, including folded groups and the loaded page. */
    fun showAtlas(filters: AtlasFilterState) {
        _atlasFilters.value = filters
    }

    /** Keep filters and the expanded page across activity recreation. */
    fun showBag(query: BagQuery) {
        _bagQuery.value = query
    }

    /** Reading a detail or pressing clear-all acknowledges only this account's markers. */
    fun markRead(assetId: Int?) {
        val snapshot = collectionState.value
        val accountId = snapshot.bagAccountId ?: return
        if (snapshot.newAssetIds.isEmpty() || assetId != null && assetId !in snapshot.newAssetIds) return
        viewModelScope.launch { collectionRepository.markRead(accountId, assetId) }
    }

    /** Bag and atlas share this path, including the character-switch guard. */
    fun useItem(item: CollectionCardModel) {
        if (!item.owned || item.assetId <= 0) return postMessage("该物品尚未拥有")
        when (item.type) {
            AssetType.CHARACTER_SKIN -> launchAction { requestSwitch(SwitchTarget.Character(item.assetId)) }
            AssetType.ACCESSORY -> editOutfit(if (item.equipped) "已卸下配件" else "已更新配件") {
                appearanceRepository.setAccessory(
                    accessoryAssetId = if (item.equipped) 0 else item.assetId,
                    expectedId = item.assetId.takeIf { item.equipped },
                )
            }
            AssetType.EMOTE -> changeEmote(item.assetId, item.equipped)
            null -> postMessage("物品类型无效")
        }
    }

    /** The dedicated drop target only ever removes an existing emote. */
    fun removeEmote(id: Int) = changeEmote(id, equipped = true)

    /** Stale cards must not reverse the intended toggle. */
    private fun changeEmote(id: Int, equipped: Boolean) = editOutfit(if (equipped) "已卸下表情" else "已使用表情") {
        appearanceRepository.toggleEmote(id, expectedEquipped = equipped)
    }

    /** The new order is published only from a successful server profile. */
    fun swapEmotes(first: Int, second: Int) = editOutfit("已调整表情顺序") {
        appearanceRepository.swapEmotes(first, second)
    }

    /** Retain the previously matching preset as the edit destination on the first change. */
    private fun editOutfit(message: String, write: suspend () -> ApiResult<*>) {
        launchAction {
            val previous = selectedBeforeEdit()
            val result = write()
            if (result is ApiResult.Success) _selectedPresetId.value = previous
            result.toOutcome(message)
        }
    }

    /** Resolve the baseline even when a matching preset was inferred at login rather than tapped. */
    private fun selectedBeforeEdit(): Int? = PresetRules.selected(
        collectionState.value.presets.take(PresetRules.LIMIT), profile.value, selectedPresetId.value,
    )?.presetId

    fun toggleFavorite(item: CollectionCardModel) {
        if (!item.owned) return postMessage("该物品尚未拥有")
        markRead(item.assetId)
        launchAction {
            val current = collectionState.value.bags.firstOrNull { it.assetId == item.assetId }
            if (current == null || current.favorite != item.favorite) return@launchAction staleSelection()
            collectionRepository.setFavorite(item.assetId, !item.favorite)
                .toOutcome(if (item.favorite) "已取消收藏" else "已收藏")
        }
    }

    /** Save and overwrite share validation; selection follows the acknowledged destination only. */
    fun saveCurrentPreset() = savePreset(null)

    /** Overwrite by stable server id, not the current visual position. */
    fun updatePreset(presetId: Int) = savePreset(presetId)

    /** A create response without an id is resolved against the refreshed list, not the old position. */
    private fun savePreset(id: Int?) {
        launchAction {
            val selection = profile.value?.outfit() ?: return@launchAction staleSelection()
            val before = collectionState.value.presets
            if (id != null && before.none { it.presetId == id }) return@launchAction staleSelection()
            val result = if (id == null) {
                collectionRepository.createPreset(selection)
            } else {
                collectionRepository.updatePreset(id, selection)
            }
            if (result is ApiResult.Success) {
                _selectedPresetId.value = id ?: collectionState.value.presets.firstOrNull { entry ->
                    before.none { it.presetId == entry.presetId } && PresetRules.matches(entry, selection)
                }?.presetId
            }
            result.toOutcome(if (id == null) "已保存当前装扮" else "已覆盖保存预设")
        }
    }

    fun deletePreset(presetId: Int) {
        launchAction {
            if (collectionState.value.presets.none { it.presetId == presetId }) return@launchAction staleSelection()
            val result = collectionRepository.deletePreset(presetId)
            if (result is ApiResult.Success) _selectedPresetId.compareAndSet(presetId, null)
            result.toOutcome("已删除预设")
        }
    }

    fun applyPreset(preset: PresetEntry) {
        launchAction { requestSwitch(SwitchTarget.Preset(preset)) }
    }

    /** Suspend only for the preference read, never while waiting for a human or holding WriteGate. */
    private suspend fun requestSwitch(target: SwitchTarget): ApiResult<String>? {
        val current = profile.value ?: return staleSelection()
        val request = PendingSwitch(current.id, current.outfit(), target)
        if (PresetRules.needsConfirmation(current, target.characterId, catalogIndex.value, collectionState.value.presets) &&
            !collectionRepository.skipSwitchConfirmation(current.id)
        ) {
            _pendingSwitch.value = request
            return null
        }
        return commitSwitch(request)
    }

    /** Dismissing a dialog has no account side effects. */
    internal fun cancelSwitch(request: PendingSwitch) {
        _pendingSwitch.compareAndSet(request, null)
    }

    /** Consume the exact request once, and only remember an acknowledged change. */
    internal fun confirmSwitch(request: PendingSwitch, remember: Boolean) {
        if (!_pendingSwitch.compareAndSet(request, null)) return
        launchAction {
            val result = commitSwitch(request)
            if (result is ApiResult.Success && remember) collectionRepository.rememberSwitchChoice(request.accountId)
            result
        }
    }

    /** Check the source account, outfit and target again after the confirmation dialog. */
    private suspend fun commitSwitch(request: PendingSwitch): ApiResult<String> {
        val current = profile.value
        if (current?.id != request.accountId || current.outfit() != request.source) return staleSelection()
        val target = request.target
        val previous = selectedBeforeEdit()
        val result = when (target) {
            is SwitchTarget.Character -> appearanceRepository.setCharacter(target.characterId).toOutcome("已切换角色")
            is SwitchTarget.Preset -> {
                if (target.entry !in collectionState.value.presets) return staleSelection()
                appearanceRepository.applyPreset(target.entry).toOutcome("已应用预设")
            }
            is SwitchTarget.Random -> appearanceRepository.replaceOutfit(target.selection) { profile, index ->
                profile.id == request.accountId && profile.outfit() == request.source &&
                    OutfitRandomizer.canApply(request.source, target.selection, collectionState.value, profile.id, index)
            }.toOutcome("已随机换装")
        }
        if (result is ApiResult.Success) {
            _selectedPresetId.value = (target as? SwitchTarget.Preset)?.entry?.presetId ?: previous
        }
        return result
    }

    /** Fail closed when a dialog no longer refers to the displayed account state. */
    private fun staleSelection() = ApiResult.Failure(ApiError.validation("当前数据已变化，请重新选择"))

    /** A recreated picker may keep only copies still allowed by the active account and mode. */
    internal fun editSynthesis(next: SynthesisDraft) {
        if (_synthesisRunning.value) return
        if (next.mode != synthesisDraft.mode) clearSynthesisResult()
        val state = collectionState.value.forProfile(profile.value)
        val index = catalogIndex.value
        synthesisDraft = when {
            !state.bagsLoaded -> next.copy(selected = emptyList())
            index == null -> next
            else -> SynthesisRules.reconcile(next, state.bags, index)
        }
    }

    /** Submit the retained draft, not a possibly stale copy held by a previous activity. */
    internal fun synthesize() {
        val draft = synthesisDraft
        val accountId = profile.value?.id ?: return
        launchAction(inventoryWrite = true) {
            if (draft != synthesisDraft || profile.value?.id != accountId) return@launchAction staleSelection()
            clearSynthesisResult()
            _synthesisRunning.value = true
            try {
                val result = collectionRepository.synthesize(
                    draft.selected, draft.mode.sameLevel, draft.protectFavorites, accountId,
                )
                when (result) {
                    is ApiResult.Failure -> result
                    is ApiResult.Success -> {
                        if (profile.value?.id != accountId) return@launchAction null
                        synthesisDraft = draft.copy(selected = emptyList())
                        pendingReveal = result.value
                        _synthesisResult.value = result.value
                        ApiResult.Success("合成成功")
                    }
                }
            } finally {
                _synthesisRunning.value = false
            }
        }
    }

    /** Each confirmed write animates once, even when consecutive rewards have equal fields. */
    internal fun takeSynthesisReveal(reward: SynthesisResult): Boolean {
        if (pendingReveal !== reward) return false
        pendingReveal = null
        return true
    }

    /** Applies a random owned outfit and lets the overlay follow the profile write. */
    fun randomizeOutfit(mode: OutfitMode = OutfitMode.FULL) {
        launchAction {
            val current = profile.value ?: return@launchAction staleSelection()
            val index = catalogIndex.value
                ?: return@launchAction ApiResult.Failure(ApiError.validation("目录尚未就绪，请稍后重试"))
            val inventory = collectionState.value
            if (!OutfitRandomizer.ready(inventory, current.id)) {
                return@launchAction ApiResult.Failure(ApiError.validation("请先同步本账号的背包"))
            }
            val source = current.outfit()
            val selection = OutfitRandomizer.pick(inventory.bags, index, source = source, mode = mode)
            if (selection == null || selection == source) {
                return@launchAction ApiResult.Failure(ApiError.validation("没有其他可用的搭配"))
            }
            requestSwitch(SwitchTarget.Random(selection))
        }
    }

    /** Mode changes and new submissions retire both the old tile and any unplayed effect. */
    private fun clearSynthesisResult() {
        pendingReveal = null
        _synthesisResult.value = null
    }

    fun openChest(place: ChestPlace) {
        val action = openChestAction ?: return
        val accountId = profile.value?.id ?: return
        launchAction {
            when (val result = action(place)) {
                is ApiResult.Success -> {
                    if (profile.value?.id != accountId) return@launchAction null
                    pendingChestReveal = result.value
                    _chestReward.value = result.value
                    null
                }
                is ApiResult.Failure -> {
                    _messages.tryEmit(ChestRules.formatError(result.error))
                    null
                }
            }
        }
    }

    fun takeChestReveal(reward: ChestReward): Boolean {
        if (pendingChestReveal !== reward) return false
        pendingChestReveal = null
        return true
    }

    fun dismissChestReward() {
        pendingChestReveal = null
        _chestReward.value = null
    }

    /** Only acknowledge a successful refresh; the old inventory remains visible on failure. */
    fun refreshBags() {
        launchAction {
            val error = collectionRepository.refreshBags().bagError
            if (error == null) ApiResult.Success("背包已刷新") else ApiResult.Failure(error)
        }
    }

    fun redeem(rawCode: String) {
        launchAction(inventoryWrite = true) {
            collectionRepository.redeem(rawCode).toOutcome("兑换成功")
        }
    }

    /** Distinguish a committed reward from an uncertain write and a failed follow-up read. */
    private fun actionNotice(result: ApiResult<String>, inventoryWrite: Boolean): String = when (result) {
        is ApiResult.Success -> if (inventoryWrite && collectionState.value.inventoryPending) {
            "${result.value}，背包待同步，请刷新背包"
        } else {
            result.value
        }
        is ApiResult.Failure -> if (inventoryWrite && result.error.writeOutcomeUnknown) {
            "结果待确认，请核对背包，勿重复提交。${result.error.displayText()}"
        } else {
            result.error.displayText()
        }
    }

    private fun launchAction(inventoryWrite: Boolean = false, block: suspend () -> ApiResult<String>?) {
        viewModelScope.launch {
            if (!actionMutex.tryLock()) {
                _messages.tryEmit("正在处理，请稍候")
                return@launch
            }
            try {
                block()?.let { _messages.tryEmit(actionNotice(it, inventoryWrite)) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                _messages.tryEmit(error.message ?: "操作失败，请稍后重试")
            } finally {
                actionMutex.unlock()
            }
        }
    }

    private fun <T> ApiResult<T>.toOutcome(success: String): ApiResult<String> = when (this) {
        is ApiResult.Failure -> this
        is ApiResult.Success -> ApiResult.Success(success)
    }

    class Factory(
        private val sessionManager: SessionManager,
        private val initializer: AppInitializer,
        private val catalogRepository: CatalogRepository,
        private val collectionRepository: CollectionRepository,
        private val appearanceRepository: AppearanceRepository,
        private val openChestAction: (suspend (ChestPlace) -> ApiResult<ChestReward>)? = null,
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            require(modelClass.isAssignableFrom(MainViewModel::class.java))
            return MainViewModel(
                sessionManager = sessionManager,
                initializer = initializer,
                catalogRepository = catalogRepository,
                collectionRepository = collectionRepository,
                appearanceRepository = appearanceRepository,
                openChestAction = openChestAction,
            ) as T
        }
    }
}

/** The same pending change is retained across rotation; it holds no Activity or dialog callback. */
internal class PendingSwitch(val accountId: Long, val source: AppearanceSelection, val target: SwitchTarget)

/** Capture the explicit destination, including the exact random draw that prompted the warning. */
internal sealed class SwitchTarget(val characterId: Int) {
    /** Equip a character, retaining compatible emotes. */
    class Character(id: Int) : SwitchTarget(id)

    /** Apply a saved outfit by its immutable snapshot. */
    class Preset(val entry: PresetEntry) : SwitchTarget(entry.characterAssetId)

    /** Apply this draw without rolling a second time on confirmation. */
    class Random(val selection: AppearanceSelection) : SwitchTarget(selection.characterAssetId)
}
