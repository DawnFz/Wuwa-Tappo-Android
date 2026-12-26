package cn.ogay.wta.core.data

import android.os.SystemClock
import cn.ogay.wta.core.model.ApiCodes
import cn.ogay.wta.core.model.Catalog
import cn.ogay.wta.core.model.ChestPanelState
import cn.ogay.wta.core.model.ChestPlace
import cn.ogay.wta.core.model.ChestReward
import cn.ogay.wta.core.model.ChestSlotSnapshot
import cn.ogay.wta.core.network.ApiError
import cn.ogay.wta.core.network.ApiErrorKind
import cn.ogay.wta.core.network.ApiResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext

/**
 * Coordinates server-clock sync, per-account monotonic cooldowns, click accounting
 * reconciliation and bag refresh for the left and right treasure chests.
 */
internal class ChestRepository(
    private val api: ChestApi,
    private val sessionManager: SessionManager,
    private val clickSync: ClickSync,
    private val collectionRepository: CollectionRepository,
    private val serverClock: ServerClock,
    private val catalogProvider: () -> Catalog?,
    private val writeGate: WriteGate,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val monotonicClock: () -> Long = SystemClock::elapsedRealtime,
    private val wallClock: () -> Long = System::currentTimeMillis,
) {
    private val openMutex = Mutex()
    private val _openingPlace = MutableStateFlow<ChestPlace?>(null)
    val openingPlace: StateFlow<ChestPlace?> = _openingPlace.asStateFlow()
    private val _clockSyncing = MutableStateFlow(false)
    val clockSyncing: StateFlow<Boolean> = _clockSyncing.asStateFlow()
    private val _stateVersion = MutableStateFlow(0L)
    val stateVersion: StateFlow<Long> = _stateVersion.asStateFlow()

    @Volatile
    private var trackedOwner: ClickOwner? = null

    @Volatile
    private var leftDeadlineElapsedMs: Long? = null

    @Volatile
    private var rightDeadlineElapsedMs: Long? = null

    @Volatile
    private var leftTotalCooldownMs: Long = ChestRules.COOLDOWN_MS

    @Volatile
    private var rightTotalCooldownMs: Long = ChestRules.COOLDOWN_MS

    suspend fun ensureClockSynced(force: Boolean = false): ApiResult<Long> = withContext(ioDispatcher) {
        if (!force && serverClock.synced.value) {
            serverClock.nowMs()?.let { return@withContext ApiResult.Success(it) }
        }
        _clockSyncing.value = true
        try {
            val result = serverClock.sync(force = force)
            if (result is ApiResult.Success) bumpVersion()
            result
        } finally {
            _clockSyncing.value = false
        }
    }

    fun snapshot(nowElapsedMs: Long = monotonicClock()): ChestPanelState {
        val currentOwner = sessionManager.clickOwner()
        if (currentOwner != trackedOwner) {
            clearDeadlines(currentOwner)
        }
        val profile = sessionManager.profile.value
        val clockReady = serverClock.synced.value && serverClock.nowMs() != null
        val serverNow = serverClock.nowMs()
        val available = profile?.let { clickSync.state.value.balance(it) ?: it.availableClicks }
        val opening = _openingPlace.value

        val left = buildSlot(
            place = ChestPlace.LEFT,
            nextEpochMs = profile?.leftTreasureChest,
            deadlineElapsedMs = leftDeadlineElapsedMs,
            totalCooldownMs = leftTotalCooldownMs,
            serverNowMs = serverNow,
            elapsedNowMs = nowElapsedMs,
            clockReady = clockReady,
            availableClicks = available,
            opening = opening == ChestPlace.LEFT,
            anyOpening = opening != null,
        )
        val right = buildSlot(
            place = ChestPlace.RIGHT,
            nextEpochMs = profile?.rightTreasureChest,
            deadlineElapsedMs = rightDeadlineElapsedMs,
            totalCooldownMs = rightTotalCooldownMs,
            serverNowMs = serverNow,
            elapsedNowMs = nowElapsedMs,
            clockReady = clockReady,
            availableClicks = available,
            opening = opening == ChestPlace.RIGHT,
            anyOpening = opening != null,
        )
        return ChestPanelState(
            clockReady = clockReady,
            clockSyncing = _clockSyncing.value,
            availableClicks = available,
            left = left,
            right = right,
        )
    }

    suspend fun openChest(place: ChestPlace): ApiResult<ChestReward> = withContext(ioDispatcher) {
        if (!openMutex.tryLock()) {
            return@withContext ApiResult.Failure(ApiError.validation("宝箱开启中，请稍候"))
        }
        try {
            if (!serverClock.synced.value) {
                when (val sync = ensureClockSynced(force = true)) {
                    is ApiResult.Failure -> return@withContext sync
                    is ApiResult.Success -> Unit
                }
            }
            var resyncProfile = false
            var refreshBagsAfter = false
            var invalidateAuth = false
            var failedSlotToClear: ChestPlace? = null

            val result: ApiResult<ChestReward> = writeGate.exclusive {
                val owner = sessionManager.clickOwner()
                    ?: return@exclusive ApiResult.Failure(
                        ApiError(kind = ApiErrorKind.AUTH, detail = "尚未登录"),
                    )
                val profile = sessionManager.profile.value
                    ?: return@exclusive ApiResult.Failure(ApiError.validation("账号资料尚未就绪"))
                if (owner != trackedOwner) {
                    clearDeadlines(owner)
                }
                val currentSnap = snapshot()
                val slot = if (place == ChestPlace.LEFT) currentSnap.left else currentSnap.right
                if (!slot.ready) {
                    return@exclusive ApiResult.Failure(
                        ApiError(kind = ApiErrorKind.BUSINESS, code = ApiCodes.CHEST_COOLDOWN, detail = "宝箱冷却中"),
                    )
                }
                val gross = clickSync.state.value.gross(profile)?.takeIf { clickBaseline(it) != null }
                    ?: return@exclusive ApiResult.Failure(
                        ApiError(
                            kind = ApiErrorKind.BUSINESS,
                            code = ApiCodes.CHEST_CLICK_INVALID,
                            detail = "缺少有效的账号累计点击数",
                        ),
                    )
                if (profile.balanceFor(gross) < ChestRules.COST) {
                    return@exclusive ApiResult.Failure(
                        ApiError(
                            kind = ApiErrorKind.BUSINESS,
                            code = ApiCodes.CHEST_INSUFFICIENT_CLICKS,
                            detail = "剩余点击数不足",
                        ),
                    )
                }
                val preCollection = collectionRepository.state.value.forProfile(profile)
                val preBags = preCollection.bags
                val preBagsLoaded = preCollection.bagsLoaded

                _openingPlace.value = place
                bumpVersion()
                try {
                    when (val apiResult = api.openChest(place, gross)) {
                        is ApiResult.Success -> {
                            val res = apiResult.value
                            val elapsedNow = monotonicClock()
                            val serverNow = serverClock.nowMs() ?: wallClock()
                            val fallbackNext = serverNow + ChestRules.COOLDOWN_MS
                            val leftNext = res.leftNextTimeMs ?: if (place == ChestPlace.LEFT) fallbackNext else null
                            val rightNext = res.rightNextTimeMs ?: if (place == ChestPlace.RIGHT) fallbackNext else null

                            recordDeadline(place, serverNow, elapsedNow, if (place == ChestPlace.LEFT) leftNext else rightNext)
                            // Advance ClickSync confirmed total before updating UserProfile so
                            // ClickTotals.observe() never double-counts concurrent local touches.
                            clickSync.acknowledgeExternal(owner, gross)
                            sessionManager.applyChestOpen(owner, gross, res.clickConsume, leftNext, rightNext)
                            refreshBagsAfter = true
                            bumpVersion()
                            ApiResult.Success(
                                ChestRules.resolveReward(res, catalogProvider()?.index, preBags, preBagsLoaded),
                            )
                        }

                        is ApiResult.Failure -> {
                            val error = apiResult.error
                            when {
                                error.isAuthFailure -> invalidateAuth = true
                                error.writeOutcomeUnknown -> {
                                    resyncProfile = true
                                    refreshBagsAfter = true
                                }
                                error.code in RESYNC_ERROR_CODES -> {
                                    resyncProfile = true
                                    failedSlotToClear = place
                                }
                            }
                            apiResult
                        }
                    }
                } finally {
                    _openingPlace.value = null
                    bumpVersion()
                }
            }

            if (invalidateAuth) {
                sessionManager.invalidateCurrentSession()
            } else {
                failedSlotToClear?.let { slotToClear ->
                    clearDeadline(slotToClear)
                    bumpVersion()
                }
                if (resyncProfile) {
                    try {
                        sessionManager.ensureProfile(force = true)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        // Best-effort resync; UI retains the original error message.
                    }
                }
                if (refreshBagsAfter) {
                    try {
                        collectionRepository.refreshBags()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        // Best-effort refresh; reward dialog still displays normally.
                    }
                }
            }
            result
        } finally {
            openMutex.unlock()
        }
    }

    private fun buildSlot(
        place: ChestPlace,
        nextEpochMs: Long?,
        deadlineElapsedMs: Long?,
        totalCooldownMs: Long,
        serverNowMs: Long?,
        elapsedNowMs: Long,
        clockReady: Boolean,
        availableClicks: Long?,
        opening: Boolean,
        anyOpening: Boolean,
    ): ChestSlotSnapshot {
        val activeDeadline = deadlineElapsedMs?.takeIf { it > elapsedNowMs }
        if (deadlineElapsedMs != null && activeDeadline == null) {
            clearDeadline(place)
        }
        val remaining = if (!clockReady && activeDeadline == null) {
            0L
        } else {
            ChestRules.remainingMs(nextEpochMs, serverNowMs, activeDeadline, elapsedNowMs)
        }
        val ready = clockReady && remaining <= 0L
        val canOpen = ready && !anyOpening && availableClicks != null && availableClicks >= ChestRules.COST
        val effectiveTotal = when {
            remaining <= 0L -> 0L
            totalCooldownMs >= remaining -> totalCooldownMs
            else -> maxOf(remaining, ChestRules.COOLDOWN_MS)
        }
        return ChestSlotSnapshot(
            place = place,
            remainingMs = remaining,
            totalCooldownMs = effectiveTotal,
            ready = ready,
            canOpen = canOpen,
            opening = opening,
        )
    }

    private fun recordDeadline(place: ChestPlace, serverNowMs: Long, elapsedNowMs: Long, nextEpochMs: Long?) {
        val duration = if (nextEpochMs != null && nextEpochMs > serverNowMs) {
            nextEpochMs - serverNowMs
        } else {
            ChestRules.COOLDOWN_MS
        }
        val deadline = elapsedNowMs + duration
        when (place) {
            ChestPlace.LEFT -> {
                leftDeadlineElapsedMs = deadline
                leftTotalCooldownMs = duration
            }
            ChestPlace.RIGHT -> {
                rightDeadlineElapsedMs = deadline
                rightTotalCooldownMs = duration
            }
        }
    }

    private fun clearDeadline(place: ChestPlace) {
        when (place) {
            ChestPlace.LEFT -> {
                leftDeadlineElapsedMs = null
                leftTotalCooldownMs = ChestRules.COOLDOWN_MS
            }
            ChestPlace.RIGHT -> {
                rightDeadlineElapsedMs = null
                rightTotalCooldownMs = ChestRules.COOLDOWN_MS
            }
        }
    }

    private fun clearDeadlines(newOwner: ClickOwner?) {
        trackedOwner = newOwner
        leftDeadlineElapsedMs = null
        rightDeadlineElapsedMs = null
        leftTotalCooldownMs = ChestRules.COOLDOWN_MS
        rightTotalCooldownMs = ChestRules.COOLDOWN_MS
    }

    private fun bumpVersion() {
        _stateVersion.update { it + 1L }
    }

    private companion object {
        val RESYNC_ERROR_CODES = setOf(
            ApiCodes.CHEST_CLICK_INVALID,
            ApiCodes.CHEST_UNAVAILABLE,
            ApiCodes.CHEST_INSUFFICIENT_CLICKS,
            ApiCodes.CHEST_COOLDOWN,
        )
    }
}
