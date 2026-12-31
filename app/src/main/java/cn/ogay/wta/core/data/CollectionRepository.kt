package cn.ogay.wta.core.data

import cn.ogay.wta.core.model.AppearanceSelection
import cn.ogay.wta.core.model.BagAsset
import cn.ogay.wta.core.model.Catalog
import cn.ogay.wta.core.model.PresetEmote
import cn.ogay.wta.core.model.PresetEntry
import cn.ogay.wta.core.model.SynthesisResult
import cn.ogay.wta.core.model.UserProfile
import cn.ogay.wta.core.network.ApiError
import cn.ogay.wta.core.network.ApiErrorKind
import cn.ogay.wta.core.network.ApiResult
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Snapshot exposed to the bag, atlas and synthesis screens. */
data class CollectionState(
    val bags: List<BagAsset> = emptyList(),
    val presets: List<PresetEntry> = emptyList(),
    val bagsLoaded: Boolean = false,
    val presetsLoaded: Boolean = false,
    val bagError: ApiError? = null,
    val presetError: ApiError? = null,
    val refreshing: Boolean = false,
    val attempted: Boolean = false,
    val inventoryPending: Boolean = false,
    val newAssetIds: Set<Int> = emptySet(),
    val bagAccountId: Long? = null,
    val presetAccountId: Long? = null,
) {
    /** Never project a previously signed-in account's inventory onto the active profile. */
    fun forProfile(profile: UserProfile?): CollectionState =
        if (
            (bagAccountId != null && bagAccountId != profile?.id) ||
            (presetAccountId != null && presetAccountId != profile?.id)
        ) {
            CollectionState()
        } else {
            this
        }

    /** Do not rely on a stale plus button or treat an unread list as an empty one. */
    val presetsReady: Boolean get() = presetsLoaded && presetError == null && !refreshing
    val canCreatePreset: Boolean get() = presetsReady && presets.size < PresetRules.LIMIT
}

/** A failed response does not prove that a write was rejected. */
internal val ApiError.writeOutcomeUnknown: Boolean
    get() = when (kind) {
        ApiErrorKind.NETWORK, ApiErrorKind.TIMEOUT, ApiErrorKind.TRANSIENT, ApiErrorKind.PARSE -> true
        else -> false
    }

/** Both confirmed and indeterminate writes require a fresh server snapshot. */
private val ApiResult<*>.requiresInventoryRead: Boolean
    get() = this is ApiResult.Success || this is ApiResult.Failure && error.writeOutcomeUnknown

/** The bootstrap only needs to trigger the collection load; tests can fake it. */
interface CollectionLoader {
    suspend fun load(force: Boolean): CollectionState
}

/**
 * Owns bags and presets. The two remote legs are sequential and tracked
 * separately: a presets failure never throws away already-loaded bags and a
 * failed refresh keeps the previous list. Writes share [WriteGate] with the
 * appearance repository.
 */
class CollectionRepository(
    private val api: CollectionApi,
    private val writeGate: WriteGate,
    private val profileProvider: () -> UserProfile?,
    private val onAuthFailure: suspend () -> Unit,
    private val catalogProvider: () -> Catalog?,
    private val onBagsLoaded: (List<BagAsset>) -> Unit = {},
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val noticeStore: BagNoticeStore? = null,
) : CollectionLoader {
    private val operationMutex = Mutex()
    private val _state = MutableStateFlow(CollectionState())
    val state: StateFlow<CollectionState> = _state.asStateFlow()

    override suspend fun load(force: Boolean): CollectionState = withContext(ioDispatcher) {
        operationMutex.withLock {
            val current = _state.value
            if (!force && current.attempted) return@withLock current
            _state.value = current.copy(refreshing = true, attempted = true)
            try {
                val bagsAuthFailed = fetchBagsLocked()
                if (!bagsAuthFailed) fetchPresetsLocked()
            } finally {
                _state.update { it.copy(refreshing = false) }
            }
            _state.value
        }
    }

    /**
     * Drops account-specific rows when a new signed-in screen is created after a
     * logout/login or process restart. The public catalog stays cached because it
     * is account-independent. In-flight reads are serialized first.
     */
    suspend fun reset() = withContext(ioDispatcher) {
        operationMutex.withLock {
            _state.value = CollectionState()
        }
    }

    /** Re-reads only the bag route, for example after a synthesis or redeem. */
    suspend fun refreshBags(): CollectionState = withContext(ioDispatcher) {
        operationMutex.withLock {
            _state.update { it.copy(refreshing = true) }
            try {
                fetchBagsLocked()
            } finally {
                _state.update { it.copy(refreshing = false) }
            }
            _state.value
        }
    }

    /** Ensures presets are loaded for the active account without pulling the full bag list. */
    suspend fun ensurePresetsLoaded(): CollectionState = withContext(ioDispatcher) {
        operationMutex.withLock {
            val accountId = profileProvider()?.id ?: return@withLock _state.value
            val current = _state.value
            if (current.presetsLoaded && (current.presetAccountId == null || current.presetAccountId == accountId)) {
                return@withLock current
            }
            _state.update { it.copy(refreshing = true) }
            try {
                fetchPresetsLocked()
            } finally {
                _state.update { it.copy(refreshing = false) }
            }
            _state.value
        }
    }

    /** Serialize read acknowledgements with refreshes and discard events from a previous account. */
    suspend fun markRead(accountId: Long, assetId: Int?) = withContext(ioDispatcher) {
        operationMutex.withLock {
            val current = _state.value
            if (current.bagAccountId != accountId || accountId != profileProvider()?.id) return@withLock
            if (assetId != null && assetId !in current.newAssetIds) return@withLock
            val unread = noticeStore?.markRead(accountId, assetId) ?: return@withLock
            _state.update { it.copy(newAssetIds = unread) }
        }
    }

    /** Missing local preferences leave the opt-in protection active. */
    suspend fun skipSwitchConfirmation(accountId: Long): Boolean = noticeStore?.skipSwitchConfirmation(accountId) == true

    /** Only a confirmed change may opt this account out of future warnings. */
    suspend fun rememberSwitchChoice(accountId: Long) {
        noticeStore?.rememberSwitchChoice(accountId)
    }

    suspend fun setFavorite(assetId: Int, favorite: Boolean): ApiResult<Unit> {
        if (assetId <= 0) {
            return ApiResult.Failure(ApiError.validation("物品 ID 无效"))
        }
        return withContext(ioDispatcher) {
            writeGate.exclusive {
                when (val result = api.setFavorite(assetId, favorite)) {
                    is ApiResult.Failure -> {
                        reportAuthFailure(result.error)
                        result
                    }

                    is ApiResult.Success -> {
                        operationMutex.withLock {
                            _state.update { current ->
                                current.copy(
                                    bags = current.bags.map { bag ->
                                        if (bag.assetId == assetId) {
                                            bag.copy(isCollect = if (favorite) 1 else 0)
                                        } else {
                                            bag
                                        }
                                    },
                                )
                            }
                        }
                        result
                    }
                }
            }
        }
    }

    /** Reserve the add slot under the same gate as list edits and re-reads. */
    suspend fun createPreset(selection: AppearanceSelection): ApiResult<Int?> = savePreset(null, selection) { current, prepared ->
        if (!current.canCreatePreset) {
            return@savePreset ApiResult.Failure(ApiError.validation("最多保存 ${PresetRules.LIMIT} 个预设"))
        }
        val result = api.createPreset(prepared)
        if (result is ApiResult.Success) {
            val id = result.value
            if (id == null || id <= 0) {
                // Rare compatibility path: without an id, re-read the list.
                fetchPresetsLocked()
            } else {
                val entry = presetFromProfile(id, prepared)
                _state.value = current.copy(presets = current.presets.filterNot { it.presetId == id } + entry)
            }
        }
        result
    }

    /** Replace an existing entry in place; never append a stale id after a refresh. */
    suspend fun updatePreset(presetId: Int, selection: AppearanceSelection): ApiResult<Unit> =
        savePreset(presetId, selection) { current, prepared ->
            val result = api.updatePreset(presetId, prepared)
            if (result is ApiResult.Success) {
                val updated = presetFromProfile(presetId, prepared)
                _state.value = current.copy(presets = current.presets.map { if (it.presetId == presetId) updated else it })
            }
            result
        }

    /** Remove only the confirmed server id, leaving the other slots in server order. */
    suspend fun deletePreset(presetId: Int): ApiResult<Unit> = presetWrite(presetId) { current ->
        val result = api.deletePreset(presetId)
        if (result is ApiResult.Success) {
            _state.value = current.copy(presets = current.presets.filterNot { it.presetId == presetId })
        }
        result
    }

    /** Serialize checks and publication with refreshes. Uncertain writes require a fresh list. */
    private suspend fun <T> presetWrite(
        id: Int?,
        send: suspend (CollectionState) -> ApiResult<T>,
    ): ApiResult<T> = withContext(ioDispatcher) {
        writeGate.exclusive {
            operationMutex.withLock {
                val current = _state.value
                if (!current.presetsReady || current.bagAccountId != null && current.bagAccountId != profileProvider()?.id) {
                    return@withLock ApiResult.Failure(ApiError.validation("请先同步预设"))
                }
                if (id != null && (id < 0 || current.presets.none { it.presetId == id })) {
                    return@withLock ApiResult.Failure(ApiError.validation("预设编号无效"))
                }
                val result = send(current)
                if (result is ApiResult.Failure) {
                    if (result.error.writeOutcomeUnknown) _state.update { it.copy(presetError = result.error) }
                    reportAuthFailure(result.error)
                }
                result
            }
        }
    }

    /** Reuse the same canonicalization for both create and update. */
    private suspend fun <T> savePreset(
        id: Int?,
        selection: AppearanceSelection,
        send: suspend (CollectionState, AppearanceSelection) -> ApiResult<T>,
    ): ApiResult<T> = presetWrite(id) { current ->
        val checked = AppearanceRules.prepare(selection.characterAssetId, selection.accessoryAssetId, selection.emoteAssetIds)
        when (checked) {
            is ApiResult.Failure -> checked
            is ApiResult.Success -> send(current, checked.value)
        }
    }

    /** Validate against the latest serialized inventory, not the earlier picker snapshot. */
    suspend fun synthesize(
        assetIds: List<Int>,
        sameLevel: Boolean,
        protectFavorites: Boolean = false,
        expectedAccountId: Long? = profileProvider()?.id,
    ): ApiResult<SynthesisResult> {
        val ids = assetIds.toList()
        return inventoryWrite { current ->
            if (expectedAccountId == null || expectedAccountId != profileProvider()?.id ||
                expectedAccountId != current.bagAccountId || !current.bagsLoaded || current.bagError != null
            ) {
                return@inventoryWrite ApiResult.Failure(ApiError.validation("请先刷新背包"))
            }
            val catalog = catalogProvider()
                ?: return@inventoryWrite ApiResult.Failure(ApiError.validation("目录尚未就绪，请稍后重试"))
            SynthesisRules.validate(ids, current.bags, sameLevel, catalog.index, protectFavorites)?.let {
                return@inventoryWrite ApiResult.Failure(it)
            }
            api.synthesize(ids, sameLevel)
        }
    }

    /** Redeeming can add items and needs the same reconciliation as synthesis. */
    suspend fun redeem(rawCode: String): ApiResult<Unit> {
        val code = rawCode.trim()
        if (code.isEmpty()) return ApiResult.Failure(ApiError.validation("请输入兑换码"))
        return inventoryWrite { api.redeem(code) }
    }

    /** Block a second consumption until a successful read, without holding the write gate during backoff. */
    private suspend fun <T> inventoryWrite(
        send: suspend (CollectionState) -> ApiResult<T>,
    ): ApiResult<T> = withContext(ioDispatcher) {
        val result = writeGate.exclusive {
            operationMutex.withLock {
                val current = _state.value
                if (current.inventoryPending) {
                    return@withLock ApiResult.Failure(ApiError.validation("背包待同步，请先刷新背包"))
                }
                val outcome = send(current)
                if (outcome.requiresInventoryRead) {
                    _state.update { it.copy(inventoryPending = true) }
                }
                outcome
            }
        }
        if (result is ApiResult.Failure) reportAuthFailure(result.error)
        if (result.requiresInventoryRead) {
            refreshBags()
        }
        result
    }

    private suspend fun fetchBagsLocked(): Boolean {
        val accountId = profileProvider()?.id
        return when (val result = api.listBags()) {
            is ApiResult.Success -> {
                if (profileProvider()?.id != accountId) return true
                val unread = accountId?.let { noticeStore?.sync(it, result.value) }.orEmpty()
                _state.update {
                    it.copy(
                        bags = result.value,
                        bagAccountId = accountId,
                        newAssetIds = unread,
                        bagsLoaded = true,
                        bagError = null,
                        inventoryPending = false,
                    )
                }
                onBagsLoaded(result.value)
                false
            }

            is ApiResult.Failure -> {
                _state.update { it.copy(bagError = result.error) }
                reportAuthFailure(result.error)
            }
        }
    }

    private suspend fun fetchPresetsLocked(): Boolean {
        val accountId = profileProvider()?.id
        return when (val result = api.listPresets()) {
            is ApiResult.Success -> {
                if (profileProvider()?.id != accountId) return true
                _state.update {
                    it.copy(
                        presets = result.value,
                        presetAccountId = accountId,
                        presetsLoaded = true,
                        presetError = null,
                    )
                }
                false
            }

            is ApiResult.Failure -> {
                _state.update { it.copy(presetError = result.error) }
                reportAuthFailure(result.error)
            }
        }
    }

    private suspend fun reportAuthFailure(error: ApiError): Boolean {
        if (!error.isAuthFailure) return false
        onAuthFailure()
        return true
    }

    private fun presetFromProfile(presetId: Int, selection: AppearanceSelection): PresetEntry {
        val profile = profileProvider()
        val character = profile?.character?.takeIf { it.id == selection.characterAssetId }
        val accessory = profile?.accessory?.takeIf { it.id == selection.accessoryAssetId }
        val profileEmotes = profile?.emote.orEmpty()
        return PresetEntry(
            presetId = presetId,
            characterAssetId = selection.characterAssetId,
            characterAssetName = character?.name.orEmpty(),
            characterOffsetX = character?.x ?: 0,
            characterOffsetY = character?.y ?: 0,
            characterMyOffsetX = character?.myX ?: 0,
            characterMyOffsetY = character?.myY ?: 0,
            accessoryAssetId = selection.accessoryAssetId,
            accessoryAssetName = accessory?.name.orEmpty(),
            accessoryOffsetX = accessory?.x ?: 0,
            accessoryOffsetY = accessory?.y ?: 0,
            accessoryMyOffsetX = accessory?.myX ?: 0,
            accessoryMyOffsetY = accessory?.myY ?: 0,
            emotes = selection.emoteAssetIds.map { emoteId ->
                val slot = profileEmotes.firstOrNull { it.id == emoteId }
                PresetEmote(
                    assetId = emoteId,
                    assetName = slot?.name.orEmpty(),
                    x = slot?.x ?: 0,
                    y = slot?.y ?: 0,
                    myX = slot?.myX ?: 0,
                    myY = slot?.myY ?: 0,
                )
            },
        )
    }

}
