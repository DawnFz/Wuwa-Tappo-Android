package cn.ogay.wta.core.data

import android.os.SystemClock
import cn.ogay.wta.core.model.ApiCodes
import cn.ogay.wta.core.model.ChestPanelState
import cn.ogay.wta.core.model.ChestPlace
import cn.ogay.wta.core.model.ChestReward
import cn.ogay.wta.core.network.ApiError
import cn.ogay.wta.core.network.ApiErrorKind
import cn.ogay.wta.core.network.ApiResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.random.Random

/** Pure decision and backoff rules for [AutoChestOpener]. */
object AutoChestPolicy {
    const val READY_BUFFER_MS = 1_000L
    const val READY_JITTER_MIN_MS = 5_000L
    const val READY_JITTER_MAX_MS = 30_000L
    const val MAX_RATE_LIMIT_RETRIES = 3

    sealed interface Decision {
        data class Open(val place: ChestPlace) : Decision
        data class Wait(val delayMs: Long) : Decision
        data object NeedClock : Decision
        data object WaitForClicks : Decision
    }

    fun nextDecision(state: ChestPanelState, jitterMs: Long = 0L): Decision {
        if (!state.clockReady) return Decision.NeedClock
        if (state.left.opening || state.right.opening) {
            return Decision.Wait(READY_BUFFER_MS)
        }
        val available = state.availableClicks
        if (available == null || available < ChestRules.COST) {
            return Decision.WaitForClicks
        }
        if (state.left.canOpen) return Decision.Open(ChestPlace.LEFT)
        if (state.right.canOpen) return Decision.Open(ChestPlace.RIGHT)
        val remaining = listOf(state.left.remainingMs, state.right.remainingMs)
            .filter { it > 0L }
            .minOrNull() ?: return Decision.WaitForClicks
        return Decision.Wait(remaining + READY_BUFFER_MS + jitterMs.coerceAtLeast(0L))
    }

    /** Returns null when auto-opening should stop/pause until re-enabled or next unlock. */
    fun failureBackoffMs(error: ApiError, consecutiveFailures: Int): Long? {
        if (error.isAuthFailure) return null
        if (error.code == ApiCodes.CHEST_ACTIVITY_NOT_STARTED) return ACTIVITY_NOT_STARTED_MS
        val attempt = consecutiveFailures.coerceAtLeast(1)
        if (error.kind == ApiErrorKind.RATE_LIMITED || error.code == ApiCodes.RATE_LIMITED) {
            if (attempt >= MAX_RATE_LIMIT_RETRIES) return null
            return when (attempt) {
                1 -> 60_000L
                2 -> 120_000L
                else -> 300_000L
            }
        }
        if (error.code in RESYNC_ERROR_CODES) {
            return when (attempt) {
                1 -> 15_000L
                2 -> 60_000L
                else -> 300_000L
            }
        }
        return when (attempt) {
            1 -> 60_000L
            2 -> 120_000L
            else -> 300_000L
        }
    }

    private const val ACTIVITY_NOT_STARTED_MS = 30L * 60_000L
    private val RESYNC_ERROR_CODES = setOf(
        ApiCodes.CHEST_CLICK_INVALID,
        ApiCodes.CHEST_UNAVAILABLE,
        ApiCodes.CHEST_INSUFFICIENT_CLICKS,
        ApiCodes.CHEST_COOLDOWN,
    )
}

/**
 * Process-scoped coordinator that automatically opens ready chests while signed in
 * and opted in. Stays active across lock screen using [AutoChestAlarmScheduler]
 * (`setAndAllowWhileIdle`) with randomized ready jitter, and re-checks on unlock.
 */
internal class AutoChestOpener(
    private val scope: CoroutineScope,
    private val enabled: Flow<Boolean>,
    private val unlocked: Flow<Boolean>,
    private val sessionManager: SessionManager,
    private val chestRepository: ChestRepository,
    private val clickState: StateFlow<ClickStatus>,
    private val alarmScheduler: AutoChestAlarmScheduler,
    private val networkAvailable: () -> Boolean,
    private val openSpacingMs: Long = 2_500L,
    private val offlineRetryMs: Long = 30_000L,
    private val monotonicClock: () -> Long = SystemClock::elapsedRealtime,
    private val readyJitterMs: () -> Long = {
        Random.nextLong(AutoChestPolicy.READY_JITTER_MIN_MS, AutoChestPolicy.READY_JITTER_MAX_MS + 1L)
    },
) {
    private val _rewards = MutableSharedFlow<ChestReward>(
        extraBufferCapacity = 8,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val rewards: SharedFlow<ChestReward> = _rewards.asSharedFlow()

    private val stepMutex = Mutex()
    private var job: Job? = null

    private val signals: Flow<Any?> = merge(
        sessionManager.profile,
        clickState,
        chestRepository.stateVersion,
    )

    private val unlockEvents: Flow<Unit> = flow {
        var sawLocked = false
        unlocked.collect { isUnlocked ->
            if (!isUnlocked) {
                sawLocked = true
            } else if (sawLocked) {
                sawLocked = false
                emit(Unit)
            }
        }
    }

    fun start() {
        if (job != null) return
        job = scope.launch {
            combine(
                enabled,
                sessionManager.state,
                sessionManager.loginEpoch,
            ) { on, state, epoch ->
                if (on && state is SessionState.SignedIn) epoch else null
            }
                .distinctUntilChanged()
                .collectLatest { activeEpoch ->
                    if (activeEpoch == null) {
                        alarmScheduler.cancel()
                        return@collectLatest
                    }
                    runLoop()
                }
        }
    }

    /** Called by AlarmManager receiver or boot receiver to process one due check and re-arm. */
    suspend fun onAlarmWake() {
        if (sessionManager.state.value !is SessionState.SignedIn || !networkAvailable()) return
        stepMutex.withLock {
            if (sessionManager.state.value !is SessionState.SignedIn || !networkAvailable()) return@withLock
            if (!chestRepository.snapshot(monotonicClock()).clockReady) {
                if (chestRepository.ensureClockSynced() is ApiResult.Failure) {
                    alarmScheduler.scheduleAt(monotonicClock() + offlineRetryMs)
                    return@withLock
                }
            }
            when (val decision = AutoChestPolicy.nextDecision(chestRepository.snapshot(monotonicClock()), readyJitterMs())) {
                is AutoChestPolicy.Decision.Open -> {
                    when (val result = chestRepository.openChest(decision.place)) {
                        is ApiResult.Success -> {
                            _rewards.tryEmit(result.value)
                            scheduleNextFromCurrent()
                        }

                        is ApiResult.Failure -> {
                            val backoff = AutoChestPolicy.failureBackoffMs(result.error, consecutiveFailures = 1)
                            if (backoff == null) {
                                alarmScheduler.cancel()
                            } else {
                                alarmScheduler.scheduleAt(monotonicClock() + backoff)
                            }
                        }
                    }
                }

                is AutoChestPolicy.Decision.Wait -> {
                    alarmScheduler.scheduleAt(monotonicClock() + decision.delayMs)
                }

                AutoChestPolicy.Decision.WaitForClicks -> {
                    alarmScheduler.cancel()
                }

                AutoChestPolicy.Decision.NeedClock -> {
                    alarmScheduler.scheduleAt(monotonicClock() + offlineRetryMs)
                }
            }
        }
    }

    private suspend fun runLoop() {
        var consecutiveFailures = 0
        while (currentCoroutineContext().isActive) {
            val now = monotonicClock()
            val snap = chestRepository.snapshot(now)
            val jitter = readyJitterMs()
            when (val decision = AutoChestPolicy.nextDecision(snap, jitter)) {
                AutoChestPolicy.Decision.NeedClock -> {
                    if (!networkAvailable()) {
                        alarmScheduler.scheduleAt(monotonicClock() + offlineRetryMs)
                        waitOrUnlock(offlineRetryMs)
                        continue
                    }
                    val sync = stepMutex.withLock {
                        if (chestRepository.snapshot(monotonicClock()).clockReady) null
                        else chestRepository.ensureClockSynced()
                    }
                    if (sync == null || sync is ApiResult.Success) {
                        consecutiveFailures = 0
                    } else if (sync is ApiResult.Failure) {
                        consecutiveFailures++
                        val backoff = AutoChestPolicy.failureBackoffMs(sync.error, consecutiveFailures)
                        if (backoff == null) {
                            alarmScheduler.cancel()
                            waitForUnlockTransition()
                            consecutiveFailures = 0
                        } else {
                            alarmScheduler.scheduleAt(monotonicClock() + backoff)
                            waitOrUnlock(backoff)
                        }
                    }
                }

                AutoChestPolicy.Decision.WaitForClicks -> {
                    alarmScheduler.cancel()
                    signals.first {
                        AutoChestPolicy.nextDecision(chestRepository.snapshot(monotonicClock())) !is
                            AutoChestPolicy.Decision.WaitForClicks
                    }
                }

                is AutoChestPolicy.Decision.Wait -> {
                    val rawWait = AutoChestPolicy.nextDecision(snap, jitterMs = 0L)
                    val targetRawElapsed = if (rawWait is AutoChestPolicy.Decision.Wait) {
                        now + rawWait.delayMs
                    } else {
                        now + decision.delayMs
                    }
                    alarmScheduler.scheduleAt(now + decision.delayMs)
                    withTimeoutOrNull(decision.delayMs) {
                        merge(
                            signals,
                            unlockEvents,
                        ).first { event ->
                            if (event === Unit) {
                                true
                            } else {
                                val next = AutoChestPolicy.nextDecision(chestRepository.snapshot(monotonicClock()))
                                next !is AutoChestPolicy.Decision.Wait ||
                                    monotonicClock() + next.delayMs < targetRawElapsed - WAKE_THRESHOLD_MS
                            }
                        }
                    }
                }

                is AutoChestPolicy.Decision.Open -> {
                    if (!networkAvailable()) {
                        alarmScheduler.scheduleAt(monotonicClock() + offlineRetryMs)
                        waitOrUnlock(offlineRetryMs)
                        continue
                    }
                    val result = try {
                        stepMutex.withLock {
                            val current = chestRepository.snapshot(monotonicClock())
                            val recheck = AutoChestPolicy.nextDecision(current)
                            if (recheck !is AutoChestPolicy.Decision.Open) return@withLock null
                            chestRepository.openChest(recheck.place)
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } ?: continue
                    when (result) {
                        is ApiResult.Success -> {
                            consecutiveFailures = 0
                            _rewards.tryEmit(result.value)
                            delay(openSpacingMs)
                        }

                        is ApiResult.Failure -> {
                            consecutiveFailures++
                            val backoff = AutoChestPolicy.failureBackoffMs(result.error, consecutiveFailures)
                            if (backoff == null) {
                                alarmScheduler.cancel()
                                waitForUnlockTransition()
                                consecutiveFailures = 0
                            } else {
                                alarmScheduler.scheduleAt(monotonicClock() + backoff)
                                waitOrUnlock(backoff)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun scheduleNextFromCurrent() {
        val now = monotonicClock()
        when (val next = AutoChestPolicy.nextDecision(chestRepository.snapshot(now), readyJitterMs())) {
            is AutoChestPolicy.Decision.Open -> alarmScheduler.scheduleAt(now + openSpacingMs)
            is AutoChestPolicy.Decision.Wait -> alarmScheduler.scheduleAt(now + next.delayMs)
            AutoChestPolicy.Decision.WaitForClicks -> alarmScheduler.cancel()
            AutoChestPolicy.Decision.NeedClock -> alarmScheduler.scheduleAt(now + offlineRetryMs)
        }
    }

    private suspend fun waitOrUnlock(delayMs: Long) {
        withTimeoutOrNull(delayMs) {
            unlockEvents.first()
        }
    }

    private suspend fun waitForUnlockTransition() {
        unlockEvents.first()
    }

    private companion object {
        const val WAKE_THRESHOLD_MS = 2_000L
    }
}
