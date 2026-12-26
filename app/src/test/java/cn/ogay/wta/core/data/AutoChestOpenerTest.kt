package cn.ogay.wta.core.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import cn.ogay.wta.core.model.ApiCodes
import cn.ogay.wta.core.model.BagAsset
import cn.ogay.wta.core.model.ChestOpenResult
import cn.ogay.wta.core.model.ChestPanelState
import cn.ogay.wta.core.model.ChestPlace
import cn.ogay.wta.core.model.ChestReward
import cn.ogay.wta.core.model.ChestSlotSnapshot
import cn.ogay.wta.core.model.PresetEntry
import cn.ogay.wta.core.model.SynthesisResult
import cn.ogay.wta.core.model.UserProfile
import cn.ogay.wta.core.network.ApiClient
import cn.ogay.wta.core.network.ApiError
import cn.ogay.wta.core.network.ApiErrorKind
import cn.ogay.wta.core.network.ApiResult
import cn.ogay.wta.core.network.OkHttpTransport
import cn.ogay.wta.core.network.RetryPolicy
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AutoChestOpenerTest {
    @Test
    fun policyPrioritizesLeftThenRightAndComputesWaitWithJitterAndBackoff() {
        val readyLeft = slot(ChestPlace.LEFT, ready = true, canOpen = true)
        val readyRight = slot(ChestPlace.RIGHT, ready = true, canOpen = true)
        val coolLeft = slot(ChestPlace.LEFT, ready = false, canOpen = false, remainingMs = 20_000L)
        val coolRight = slot(ChestPlace.RIGHT, ready = false, canOpen = false, remainingMs = 8_000L)

        assertEquals(
            AutoChestPolicy.Decision.NeedClock,
            AutoChestPolicy.nextDecision(ChestPanelState(false, false, 2_000L, readyLeft, readyRight)),
        )
        assertEquals(
            AutoChestPolicy.Decision.WaitForClicks,
            AutoChestPolicy.nextDecision(ChestPanelState(true, false, 999L, readyLeft, readyRight)),
        )
        assertEquals(
            AutoChestPolicy.Decision.Open(ChestPlace.LEFT),
            AutoChestPolicy.nextDecision(ChestPanelState(true, false, 2_000L, readyLeft, readyRight)),
        )
        assertEquals(
            AutoChestPolicy.Decision.Open(ChestPlace.RIGHT),
            AutoChestPolicy.nextDecision(ChestPanelState(true, false, 2_000L, coolLeft, readyRight)),
        )
        assertEquals(
            AutoChestPolicy.Decision.Wait(8_000L + AutoChestPolicy.READY_BUFFER_MS + 12_000L),
            AutoChestPolicy.nextDecision(ChestPanelState(true, false, 2_000L, coolLeft, coolRight), jitterMs = 12_000L),
        )

        assertNull(AutoChestPolicy.failureBackoffMs(ApiError(ApiErrorKind.AUTH, code = 90002), 1))
        assertEquals(
            30L * 60_000L,
            AutoChestPolicy.failureBackoffMs(ApiError(ApiErrorKind.BUSINESS, code = ApiCodes.CHEST_ACTIVITY_NOT_STARTED), 1),
        )
        assertEquals(60_000L, AutoChestPolicy.failureBackoffMs(ApiError(ApiErrorKind.RATE_LIMITED, code = 10007), 1))
        assertEquals(120_000L, AutoChestPolicy.failureBackoffMs(ApiError(ApiErrorKind.RATE_LIMITED, code = 10007), 2))
        assertNull(AutoChestPolicy.failureBackoffMs(ApiError(ApiErrorKind.RATE_LIMITED, code = 10007), 3))
        assertEquals(15_000L, AutoChestPolicy.failureBackoffMs(ApiError(ApiErrorKind.BUSINESS, code = ApiCodes.CHEST_COOLDOWN), 1))
        assertEquals(60_000L, AutoChestPolicy.failureBackoffMs(ApiError(ApiErrorKind.BUSINESS, code = ApiCodes.CHEST_COOLDOWN), 2))
        assertEquals(300_000L, AutoChestPolicy.failureBackoffMs(ApiError(ApiErrorKind.BUSINESS, code = ApiCodes.CHEST_COOLDOWN), 3))
        assertEquals(60_000L, AutoChestPolicy.failureBackoffMs(ApiError(ApiErrorKind.TIMEOUT), 1))
    }

    @Test
    fun opensWhileScreenLockedAndCancelsAlarmWhenDisabled() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val enabled = MutableStateFlow(false)
        val unlocked = MutableStateFlow(false)
        val alarm = FakeAlarmScheduler()
        val opened = mutableListOf<ChestPlace>()
        val emitted = mutableListOf<ChestReward>()

        val session = signedInSession(UserProfile(id = 1, totalClickCount = 5_000, totalClickConsume = 0))
        val clock = serverClock { testScheduler.currentTime }.apply { record(1_700_000_000_000L) }
        val repo = ChestRepository(
            api = object : ChestApi {
                override suspend fun openChest(place: ChestPlace, clickNum: Long): ApiResult<ChestOpenResult> {
                    opened += place
                    return ApiResult.Success(
                        ChestOpenResult(place, assetId = 10 + opened.size, assetName = "Item-${place.apiValue}", assetType = "emote", rarity = "common", clickConsume = 1_000L),
                    )
                }
            },
            sessionManager = session,
            clickSync = ClickSync(session, ClickStore(memoryPrefs()), WriteGate()) { emptyFlow() },
            collectionRepository = emptyCollection(session, dispatcher),
            serverClock = clock,
            catalogProvider = { null },
            writeGate = WriteGate(),
            ioDispatcher = dispatcher,
            monotonicClock = { testScheduler.currentTime },
            wallClock = { 1_700_000_000_000L + testScheduler.currentTime },
        )
        val opener = AutoChestOpener(
            scope = backgroundScope,
            enabled = enabled,
            unlocked = unlocked,
            sessionManager = session,
            chestRepository = repo,
            clickState = MutableStateFlow(ClickStatus()),
            alarmScheduler = alarm,
            networkAvailable = { true },
            openSpacingMs = 2_500L,
            monotonicClock = { testScheduler.currentTime },
            readyJitterMs = { 7_000L },
        )
        backgroundScope.launch { opener.rewards.collect { emitted += it } }
        opener.start()
        runCurrent()
        assertTrue(opened.isEmpty())
        assertEquals(1, alarm.cancels)

        // Screen is locked (unlocked = false), yet auto-open still runs when enabled.
        enabled.value = true
        runCurrent()
        assertEquals(listOf(ChestPlace.LEFT), opened)
        assertEquals(1, emitted.size)

        advanceTimeBy(2_499L)
        runCurrent()
        assertEquals(listOf(ChestPlace.LEFT), opened)

        advanceTimeBy(1L)
        runCurrent()
        assertEquals(listOf(ChestPlace.LEFT, ChestPlace.RIGHT), opened)
        assertEquals(2, emitted.size)
        // Advance past the post-open spacing delay so the loop schedules the next cooldown alarm.
        advanceTimeBy(2_500L)
        runCurrent()
        // LEFT started its 30m cooldown at t=0 -> alarm scheduled at 0 + 30m + buffer + jitter
        assertEquals(ChestRules.COOLDOWN_MS + AutoChestPolicy.READY_BUFFER_MS + 7_000L, alarm.scheduled.last())

        // Disabling cancels the pending alarm.
        enabled.value = false
        runCurrent()
        assertEquals(2, alarm.cancels)
    }

    @Test
    fun schedulesAlarmWithJitterAndAlarmWakeOpensReadyChest() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val serverStart = 1_700_000_000_000L
        val session = signedInSession(
            UserProfile(
                id = 1,
                totalClickCount = 2_000,
                totalClickConsume = 0,
                leftTreasureChest = serverStart + 5_000L,
                rightTreasureChest = serverStart + 90_000L,
            ),
        )
        val alarm = FakeAlarmScheduler()
        val opened = mutableListOf<ChestPlace>()
        val clock = serverClock { testScheduler.currentTime }.apply { record(serverStart) }
        val repo = ChestRepository(
            api = object : ChestApi {
                override suspend fun openChest(place: ChestPlace, clickNum: Long): ApiResult<ChestOpenResult> {
                    opened += place
                    return ApiResult.Success(ChestOpenResult(place, 1, "A", "emote", "common", 1_000L))
                }
            },
            sessionManager = session,
            clickSync = ClickSync(session, ClickStore(memoryPrefs()), WriteGate()) { emptyFlow() },
            collectionRepository = emptyCollection(session, dispatcher),
            serverClock = clock,
            catalogProvider = { null },
            writeGate = WriteGate(),
            ioDispatcher = dispatcher,
            monotonicClock = { testScheduler.currentTime },
            wallClock = { serverStart + testScheduler.currentTime },
        )
        val opener = AutoChestOpener(
            scope = backgroundScope,
            enabled = MutableStateFlow(true),
            unlocked = MutableStateFlow(false),
            sessionManager = session,
            chestRepository = repo,
            clickState = MutableStateFlow(ClickStatus()),
            alarmScheduler = alarm,
            networkAvailable = { true },
            monotonicClock = { testScheduler.currentTime },
            readyJitterMs = { 5_000L },
        )
        opener.start()
        runCurrent()
        assertTrue(opened.isEmpty())
        assertEquals(listOf(5_000L + 1_000L + 5_000L), alarm.scheduled)

        advanceTimeBy(10_999L)
        runCurrent()
        assertTrue(opened.isEmpty())

        // Simulate AlarmManager firing right at the scheduled deadline.
        advanceTimeBy(1L)
        opener.onAlarmWake()
        runCurrent()
        assertEquals(listOf(ChestPlace.LEFT), opened)
        assertTrue(alarm.scheduled.size >= 2)
    }

    @Test
    fun pausesAfterThreeRateLimitErrorsCancelsAlarmAndResumesOnUnlock() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val unlocked = MutableStateFlow(true)
        val alarm = FakeAlarmScheduler()
        var calls = 0
        var shouldSucceed = false
        val session = signedInSession(UserProfile(id = 1, totalClickCount = 2_000, totalClickConsume = 0))
        val clock = serverClock { testScheduler.currentTime }.apply { record(1_700_000_000_000L) }
        val repo = ChestRepository(
            api = object : ChestApi {
                override suspend fun openChest(place: ChestPlace, clickNum: Long): ApiResult<ChestOpenResult> {
                    calls++
                    return if (shouldSucceed) {
                        ApiResult.Success(ChestOpenResult(place, 1, "A", "emote", "common", 1_000L))
                    } else {
                        ApiResult.Failure(ApiError(ApiErrorKind.RATE_LIMITED, code = ApiCodes.RATE_LIMITED))
                    }
                }
            },
            sessionManager = session,
            clickSync = ClickSync(session, ClickStore(memoryPrefs()), WriteGate()) { emptyFlow() },
            collectionRepository = emptyCollection(session, dispatcher),
            serverClock = clock,
            catalogProvider = { null },
            writeGate = WriteGate(),
            ioDispatcher = dispatcher,
            monotonicClock = { testScheduler.currentTime },
            wallClock = { 1_700_000_000_000L + testScheduler.currentTime },
        )
        val opener = AutoChestOpener(
            scope = backgroundScope,
            enabled = MutableStateFlow(true),
            unlocked = unlocked,
            sessionManager = session,
            chestRepository = repo,
            clickState = MutableStateFlow(ClickStatus()),
            alarmScheduler = alarm,
            networkAvailable = { true },
            monotonicClock = { testScheduler.currentTime },
            readyJitterMs = { 0L },
        )
        opener.start()
        runCurrent()
        assertEquals(1, calls)

        advanceTimeBy(60_000L)
        runCurrent()
        assertEquals(2, calls)

        advanceTimeBy(120_000L)
        runCurrent()
        assertEquals(3, calls)
        assertEquals(1, alarm.cancels)

        // Paused after 3rd rate-limit error
        advanceTimeBy(600_000L)
        runCurrent()
        assertEquals(3, calls)

        // Lock -> unlock resumes auto-opening
        shouldSucceed = true
        unlocked.value = false
        runCurrent()
        unlocked.value = true
        runCurrent()
        assertEquals(4, calls)
    }

    private class FakeAlarmScheduler : AutoChestAlarmScheduler {
        val scheduled = mutableListOf<Long>()
        var cancels = 0
        override fun scheduleAt(triggerElapsedMs: Long) { scheduled += triggerElapsedMs }
        override fun cancel() { cancels++ }
    }

    private fun slot(place: ChestPlace, ready: Boolean, canOpen: Boolean, remainingMs: Long = 0L) =
        ChestSlotSnapshot(place, remainingMs, if (remainingMs > 0L) ChestRules.COOLDOWN_MS else 0L, ready, canOpen, opening = false)

    private suspend fun signedInSession(profile: UserProfile): SessionManager {
        val session = SessionManager(
            object : SessionStore {
                private var current = StoredSession()
                override suspend fun read() = current
                override suspend fun write(session: StoredSession) { current = session }
            },
            object : AuthApi {
                override suspend fun requestUidCode(playerId: Long): ApiResult<Unit> = ApiResult.Success(Unit)
                override suspend fun loginWithUid(playerId: Long, code: Int): ApiResult<IssuedToken> =
                    ApiResult.Success(IssuedToken("tok", null))
                override suspend fun fetchProfile(token: String): ApiResult<UserProfile> = ApiResult.Success(profile)
                override suspend fun renewToken(token: String): ApiResult<Long?> = ApiResult.Success(null)
            },
            SessionTokenHolder(),
        )
        session.signInWithToken("tok")
        return session
    }

    private fun serverClock(monotonic: () -> Long) = ServerClock(
        ApiClient(
            baseUrl = "https://example.invalid/",
            transport = OkHttpTransport(OkHttpClient()),
            json = Json { ignoreUnknownKeys = true },
            retryPolicy = RetryPolicy(),
        ),
        monotonicClock = monotonic,
    )

    private fun memoryPrefs(): DataStore<Preferences> = object : DataStore<Preferences> {
        override val data = MutableStateFlow(emptyPreferences())
        override suspend fun updateData(transform: suspend (Preferences) -> Preferences) =
            transform(data.value).also { data.value = it }
    }

    private fun emptyCollection(session: SessionManager, dispatcher: kotlinx.coroutines.CoroutineDispatcher) =
        CollectionRepository(
            api = object : CollectionApi {
                override suspend fun listBags(): ApiResult<List<BagAsset>> = ApiResult.Success(emptyList())
                override suspend fun listPresets(): ApiResult<List<PresetEntry>> = ApiResult.Success(emptyList())
                override suspend fun setFavorite(assetId: Int, favorite: Boolean): ApiResult<Unit> = ApiResult.Success(Unit)
                override suspend fun createPreset(selection: cn.ogay.wta.core.model.AppearanceSelection): ApiResult<Int?> = ApiResult.Success(1)
                override suspend fun updatePreset(presetId: Int, selection: cn.ogay.wta.core.model.AppearanceSelection): ApiResult<Unit> = ApiResult.Success(Unit)
                override suspend fun deletePreset(presetId: Int): ApiResult<Unit> = ApiResult.Success(Unit)
                override suspend fun synthesize(assetIds: List<Int>, sameLevel: Boolean): ApiResult<SynthesisResult> = ApiResult.Success(SynthesisResult(1))
                override suspend fun redeem(code: String): ApiResult<Unit> = ApiResult.Success(Unit)
            },
            writeGate = WriteGate(),
            profileProvider = { session.profile.value },
            onAuthFailure = {},
            catalogProvider = { null },
            ioDispatcher = dispatcher,
        )
}
