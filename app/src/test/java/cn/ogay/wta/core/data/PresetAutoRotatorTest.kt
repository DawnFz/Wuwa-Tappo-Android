package cn.ogay.wta.core.data

import cn.ogay.wta.core.model.ApiCodes
import cn.ogay.wta.core.model.AppearanceSlot
import cn.ogay.wta.core.model.PresetEntry
import cn.ogay.wta.core.model.PresetRotationConfig
import cn.ogay.wta.core.model.PresetRotationOrder
import cn.ogay.wta.core.model.PresetRotationUnit
import cn.ogay.wta.core.model.UserProfile
import cn.ogay.wta.core.network.ApiError
import cn.ogay.wta.core.network.ApiErrorKind
import cn.ogay.wta.core.network.ApiResult
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.random.Random

@OptIn(ExperimentalCoroutinesApi::class)
class PresetAutoRotatorTest {
    private val preset1 = PresetEntry(presetId = 10, characterAssetId = 101, accessoryAssetId = 201)
    private val preset2 = PresetEntry(presetId = 20, characterAssetId = 102, accessoryAssetId = 202)
    private val preset3 = PresetEntry(presetId = 30, characterAssetId = 103, accessoryAssetId = 0)

    private fun profileFor(preset: PresetEntry): UserProfile = UserProfile(
        id = 1L,
        nickname = "tester",
        playerId = "1001",
        character = AppearanceSlot(id = preset.characterAssetId),
        accessory = preset.accessoryAssetId.takeIf { it > 0 }?.let { AppearanceSlot(id = it) },
        emote = emptyList(),
    )

    @Test
    fun configSnapsFiveMinuteStepsAndMapsSliders() {
        assertEquals(5, PresetRotationConfig.snapMinutes(1))
        assertEquals(5, PresetRotationConfig.snapMinutes(7))
        assertEquals(10, PresetRotationConfig.snapMinutes(8))
        assertEquals(60, PresetRotationConfig.snapMinutes(99))

        for (step in 0..PresetRotationConfig.MINUTE_SLIDER_MAX) {
            val minutes = PresetRotationConfig.minutesForStep(step)
            assertEquals(step, PresetRotationConfig.stepForMinutes(minutes))
            assertEquals(5 + step * 5, minutes)
        }
        for (step in 0..PresetRotationConfig.HOUR_SLIDER_MAX) {
            val hours = PresetRotationConfig.hoursForStep(step)
            assertEquals(step, PresetRotationConfig.stepForHours(hours))
            assertEquals(1 + step, hours)
        }
        assertEquals(15 * 60_000L, PresetRotationConfig(unit = PresetRotationUnit.MINUTES, minutes = 15).intervalMs)
        assertEquals(6 * 3_600_000L, PresetRotationConfig(unit = PresetRotationUnit.HOURS, hours = 6).intervalMs)
    }

    @Test
    fun pickNextHandlesSequentialRandomAndInsufficientPresets() {
        assertNull(PresetRotationRules.pickNext(emptyList(), null, 0, PresetRotationOrder.SEQUENTIAL))
        assertNull(PresetRotationRules.pickNext(listOf(preset1), profileFor(preset1), 10, PresetRotationOrder.SEQUENTIAL))

        val list = listOf(preset1, preset2, preset3)
        assertEquals(preset2, PresetRotationRules.pickNext(list, profileFor(preset1), 0, PresetRotationOrder.SEQUENTIAL))
        assertEquals(preset3, PresetRotationRules.pickNext(list, profileFor(preset2), 20, PresetRotationOrder.SEQUENTIAL))
        assertEquals(preset1, PresetRotationRules.pickNext(list, profileFor(preset3), 30, PresetRotationOrder.SEQUENTIAL))
        val custom = UserProfile(id = 1L, character = AppearanceSlot(id = 999))
        assertEquals(preset1, PresetRotationRules.pickNext(list, custom, 0, PresetRotationOrder.SEQUENTIAL))

        val rng = Random(42)
        repeat(50) {
            val picked = PresetRotationRules.pickNext(list, profileFor(preset2), 20, PresetRotationOrder.RANDOM, rng)
            assertNotNull(picked)
            assertNotEquals(preset2.presetId, picked?.presetId)
        }
    }

    @Test
    fun remainingDelayClampsPastAndReanchorsMissingOrBackwardClock() {
        val interval = 30 * 60_000L
        assertNull(PresetRotationRules.remainingDelayMs(0L, interval, 1_000L))
        assertEquals(10 * 60_000L, PresetRotationRules.remainingDelayMs(1_000L + 10 * 60_000L, interval, 1_000L))
        assertEquals(0L, PresetRotationRules.remainingDelayMs(500L, interval, 1_000L))
        assertNull(PresetRotationRules.remainingDelayMs(1_000L + interval + 60_000L, interval, 1_000L))
    }

    @Test
    fun rotatorCyclesSequentiallyAndCatchesUpOnceAfterLock() = runTest {
        var now = 1_700_000_000_000L
        val interval = 5 * 60_000L
        val config = MutableStateFlow(
            PresetRotationConfig(
                enabled = true,
                unit = PresetRotationUnit.MINUTES,
                minutes = 5,
                order = PresetRotationOrder.SEQUENTIAL,
                nextRotateAtMs = now + interval,
            ),
        )
        val unlocked = MutableStateFlow(true)
        val sessionState = MutableStateFlow<SessionState>(SessionState.SignedIn("1001", "tester", null))
        val loginEpoch = MutableStateFlow(1L)
        var currentProfile = profileFor(preset1)
        val collectionState = MutableStateFlow(CollectionState())
        var ensurePresetCalls = 0
        val applied = mutableListOf<Int>()

        val rotator = PresetAutoRotator(
            scope = backgroundScope,
            configFlow = config,
            unlocked = unlocked,
            sessionState = sessionState,
            loginEpoch = loginEpoch,
            profileProvider = { currentProfile },
            collectionState = collectionState,
            ensurePresetsLoaded = {
                ensurePresetCalls++
                val loaded = CollectionState(
                    presets = listOf(preset1, preset2, preset3),
                    presetAccountId = 1L,
                    presetsLoaded = true,
                )
                collectionState.value = loaded
                loaded
            },
            applyPreset = { preset ->
                applied += preset.presetId
                currentProfile = profileFor(preset)
                ApiResult.Success(currentProfile)
            },
            saveSchedule = { nextAt, lastId ->
                config.update { it.copy(nextRotateAtMs = nextAt, lastPresetId = lastId) }
            },
            networkAvailable = { true },
            clock = { now },
        )
        rotator.start()
        runCurrent()
        assertEquals(emptyList<Int>(), applied)

        // Advance 5 minutes while awake -> loads presets lazily and applies preset2.
        now += interval
        advanceTimeBy(interval)
        runCurrent()
        assertEquals(1, ensurePresetCalls)
        assertEquals(listOf(20), applied)
        assertEquals(now + interval, config.value.nextRotateAtMs)
        assertEquals(20, config.value.lastPresetId)

        // Lock screen for 20 minutes (4 intervals) -> zero calls while locked.
        unlocked.value = false
        runCurrent()
        now += 4 * interval
        advanceTimeBy(4 * interval)
        runCurrent()
        assertEquals(listOf(20), applied)

        // Unlock -> catches up ONCE immediately to preset3 and schedules next at now + interval.
        unlocked.value = true
        runCurrent()
        assertEquals(listOf(20, 30), applied)
        assertEquals(now + interval, config.value.nextRotateAtMs)
        assertEquals(30, config.value.lastPresetId)
    }

    @Test
    fun rotatorBacksOffOnRateLimitAndResumesOnNextUnlock() = runTest {
        var now = 1_700_000_000_000L
        val config = MutableStateFlow(
            PresetRotationConfig(
                enabled = true,
                unit = PresetRotationUnit.MINUTES,
                minutes = 5,
                nextRotateAtMs = now,
            ),
        )
        val unlocked = MutableStateFlow(true)
        val sessionState = MutableStateFlow<SessionState>(SessionState.SignedIn("1001", "tester", null))
        val loginEpoch = MutableStateFlow(1L)
        var currentProfile = profileFor(preset1)
        val collectionState = MutableStateFlow(
            CollectionState(presets = listOf(preset1, preset2), presetAccountId = 1L, presetsLoaded = true),
        )
        var failRateLimit = true
        var attempts = 0

        val rotator = PresetAutoRotator(
            scope = backgroundScope,
            configFlow = config,
            unlocked = unlocked,
            sessionState = sessionState,
            loginEpoch = loginEpoch,
            profileProvider = { currentProfile },
            collectionState = collectionState,
            ensurePresetsLoaded = { collectionState.value },
            applyPreset = { preset ->
                attempts++
                if (failRateLimit) {
                    ApiResult.Failure(ApiError(ApiErrorKind.RATE_LIMITED, code = ApiCodes.RATE_LIMITED))
                } else {
                    currentProfile = profileFor(preset)
                    ApiResult.Success(currentProfile)
                }
            },
            saveSchedule = { nextAt, lastId ->
                config.update { it.copy(nextRotateAtMs = nextAt, lastPresetId = lastId) }
            },
            networkAvailable = { true },
            clock = { now },
        )
        rotator.start()
        runCurrent()
        assertEquals(1, attempts)

        // Two rate-limit retries spaced by 10 minutes, then pauses on 3rd failure.
        now += PresetRotationRules.RATE_LIMIT_BACKOFF_MS
        advanceTimeBy(PresetRotationRules.RATE_LIMIT_BACKOFF_MS)
        runCurrent()
        assertEquals(2, attempts)

        now += PresetRotationRules.RATE_LIMIT_BACKOFF_MS
        advanceTimeBy(PresetRotationRules.RATE_LIMIT_BACKOFF_MS)
        runCurrent()
        assertEquals(3, attempts)

        // Further waiting stays paused until next unlock.
        now += PresetRotationRules.RATE_LIMIT_BACKOFF_MS * 3
        advanceTimeBy(PresetRotationRules.RATE_LIMIT_BACKOFF_MS * 3)
        runCurrent()
        assertEquals(3, attempts)

        failRateLimit = false
        unlocked.value = false
        runCurrent()
        unlocked.value = true
        runCurrent()
        assertEquals(4, attempts)
        assertEquals(preset2.presetId, config.value.lastPresetId)
    }
}
