package cn.ogay.wta.core.data

import cn.ogay.wta.core.model.ApiCodes
import cn.ogay.wta.core.model.PresetEntry
import cn.ogay.wta.core.model.PresetRotationConfig
import cn.ogay.wta.core.model.PresetRotationOrder
import cn.ogay.wta.core.model.PresetRotationUnit
import cn.ogay.wta.core.model.UserProfile
import cn.ogay.wta.core.network.ApiError
import cn.ogay.wta.core.network.ApiErrorKind
import cn.ogay.wta.core.network.ApiResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.random.Random

/** Pure selection, schedule clamping and failure-backoff rules for [PresetAutoRotator]. */
object PresetRotationRules {
    const val MIN_PRESETS = 2
    const val MAX_RATE_LIMIT_RETRIES = 3
    const val RATE_LIMIT_BACKOFF_MS = 10L * 60_000L

    fun validPresets(presets: List<PresetEntry>): List<PresetEntry> =
        presets.filter { it.presetId > 0 && it.characterAssetId > 0 }

    /**
     * Picks the next preset to apply. Returns null when fewer than two valid
     * presets exist so the rotator never spams the server with no-op writes.
     */
    fun pickNext(
        presets: List<PresetEntry>,
        currentProfile: UserProfile?,
        lastPresetId: Int,
        order: PresetRotationOrder,
        random: Random = Random.Default,
    ): PresetEntry? {
        val candidates = validPresets(presets)
        if (candidates.size < MIN_PRESETS) return null
        val outfit = currentProfile?.outfit()
        val currentIndex = when {
            outfit != null && lastPresetId > 0 -> {
                candidates.indexOfFirst { it.presetId == lastPresetId && PresetRules.matches(it, outfit) }
                    .takeIf { it >= 0 }
                    ?: candidates.indexOfFirst { PresetRules.matches(it, outfit) }
                        .takeIf { it >= 0 }
                    ?: candidates.indexOfFirst { it.presetId == lastPresetId }
            }

            outfit != null -> candidates.indexOfFirst { PresetRules.matches(it, outfit) }
            lastPresetId > 0 -> candidates.indexOfFirst { it.presetId == lastPresetId }
            else -> -1
        }
        return when (order) {
            PresetRotationOrder.SEQUENTIAL -> {
                if (currentIndex >= 0) {
                    candidates[(currentIndex + 1) % candidates.size]
                } else {
                    candidates.first()
                }
            }

            PresetRotationOrder.RANDOM -> {
                val pool = if (currentIndex >= 0) {
                    candidates.filterIndexed { index, _ -> index != currentIndex }
                } else {
                    candidates
                }
                pool.randomOrNull(random)
            }
        }
    }

    /**
     * Returns the remaining delay until the next rotation, or null when the
     * persisted timestamp is missing or farther ahead than one full interval
     * (e.g. first enable or backward wall-clock jump) and should be re-anchored.
     */
    fun remainingDelayMs(nextRotateAtMs: Long, intervalMs: Long, nowMs: Long): Long? {
        if (nextRotateAtMs <= 0L) return null
        val diff = nextRotateAtMs - nowMs
        if (diff > intervalMs) return null
        return diff.coerceAtLeast(0L)
    }

    /** Returns null when rotation should pause until the next unlock or setting change. */
    fun failureBackoffMs(error: ApiError, consecutiveFailures: Int): Long? {
        if (error.isAuthFailure) return null
        val attempt = consecutiveFailures.coerceAtLeast(1)
        if (error.kind == ApiErrorKind.RATE_LIMITED || error.code == ApiCodes.RATE_LIMITED) {
            return if (attempt >= MAX_RATE_LIMIT_RETRIES) null else RATE_LIMIT_BACKOFF_MS
        }
        return when (attempt) {
            1 -> 60_000L
            2 -> 120_000L
            else -> 300_000L
        }
    }
}

/**
 * Process-scoped coordinator that automatically applies saved account presets
 * on the user's configured schedule. Sleeps with zero wakeups while locked and
 * catches up once immediately on unlock when the persisted deadline has passed.
 */
internal class PresetAutoRotator(
    private val scope: CoroutineScope,
    private val configFlow: Flow<PresetRotationConfig>,
    private val unlocked: Flow<Boolean>,
    private val sessionState: StateFlow<SessionState>,
    private val loginEpoch: StateFlow<Long>,
    private val profileProvider: () -> UserProfile?,
    private val collectionState: StateFlow<CollectionState>,
    private val ensurePresetsLoaded: suspend () -> CollectionState,
    private val applyPreset: suspend (PresetEntry) -> ApiResult<UserProfile>,
    private val saveSchedule: suspend (nextRotateAtMs: Long, lastPresetId: Int) -> Unit,
    private val networkAvailable: () -> Boolean,
    private val clock: () -> Long = System::currentTimeMillis,
    private val random: Random = Random.Default,
    private val offlineRetryMs: Long = 30_000L,
) {
    private var job: Job? = null

    private data class ActiveKey(
        val unit: PresetRotationUnit,
        val minutes: Int,
        val hours: Int,
        val order: PresetRotationOrder,
        val loginEpoch: Long,
    )

    fun start() {
        if (job != null) return
        job = scope.launch {
            combine(
                configFlow,
                unlocked,
                sessionState,
                loginEpoch,
            ) { config, isUnlocked, state, epoch ->
                if (config.enabled && isUnlocked && state is SessionState.SignedIn) {
                    ActiveKey(
                        unit = config.unit,
                        minutes = config.minutes,
                        hours = config.hours,
                        order = config.order,
                        loginEpoch = epoch,
                    )
                } else {
                    null
                }
            }
                .distinctUntilChanged()
                .collectLatest { key ->
                    if (key != null) runLoop(key)
                }
        }
    }

    private suspend fun runLoop(key: ActiveKey) {
        var consecutiveFailures = 0
        while (currentCoroutineContext().isActive) {
            val config = configFlow.first().sanitized()
            if (!config.enabled) return
            val intervalMs = config.intervalMs
            val now = clock()
            val remaining = PresetRotationRules.remainingDelayMs(config.nextRotateAtMs, intervalMs, now)
            if (remaining == null) {
                val anchoredAt = now + intervalMs
                saveScheduleSafely(anchoredAt, config.lastPresetId)
                delay(intervalMs)
                continue
            }
            if (remaining > 0L) {
                delay(remaining)
                continue
            }

            if (!networkAvailable()) {
                delay(offlineRetryMs)
                continue
            }

            val profile = profileProvider() ?: return
            val loadedState = try {
                val current = collectionState.value.forProfile(profile)
                if (current.presetsLoaded) current else ensurePresetsLoaded().forProfile(profile)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                delay(offlineRetryMs)
                continue
            }
            if (!loadedState.presetsLoaded) {
                consecutiveFailures++
                val backoff = PresetRotationRules.failureBackoffMs(
                    loadedState.presetError ?: ApiError(ApiErrorKind.NETWORK, detail = "无法加载预设"),
                    consecutiveFailures,
                ) ?: return
                delay(backoff)
                continue
            }

            val next = PresetRotationRules.pickNext(
                presets = loadedState.presets,
                currentProfile = profileProvider(),
                lastPresetId = config.lastPresetId,
                order = key.order,
                random = random,
            )
            if (next == null) {
                // Fewer than 2 valid presets: sleep quietly until the preset list changes.
                collectionState.first { state ->
                    val scoped = state.forProfile(profileProvider())
                    scoped.presetsLoaded && PresetRotationRules.validPresets(scoped.presets).size >= PresetRotationRules.MIN_PRESETS
                }
                continue
            }

            val result = try {
                applyPreset(next)
            } catch (cancelled: CancellationException) {
                throw cancelled
            }
            when (result) {
                is ApiResult.Success -> {
                    consecutiveFailures = 0
                    val nextAt = clock() + intervalMs
                    saveScheduleSafely(nextAt, next.presetId)
                    delay(intervalMs)
                }

                is ApiResult.Failure -> {
                    consecutiveFailures++
                    val backoff = PresetRotationRules.failureBackoffMs(result.error, consecutiveFailures) ?: return
                    delay(backoff)
                }
            }
        }
    }

    private suspend fun saveScheduleSafely(nextAtMs: Long, lastPresetId: Int) {
        try {
            saveSchedule(nextAtMs, lastPresetId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Non-fatal preference write; next loop iteration re-checks state.
        }
    }
}
