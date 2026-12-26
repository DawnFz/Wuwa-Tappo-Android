package cn.ogay.wta.core.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import cn.ogay.wta.core.model.ApiCodes
import cn.ogay.wta.core.model.BagAsset
import cn.ogay.wta.core.model.ChestOpenResult
import cn.ogay.wta.core.model.ChestPlace
import cn.ogay.wta.core.model.PresetEntry
import cn.ogay.wta.core.model.SynthesisResult
import cn.ogay.wta.core.model.UserProfile
import cn.ogay.wta.core.network.ApiClient
import cn.ogay.wta.core.network.ApiError
import cn.ogay.wta.core.network.ApiErrorKind
import cn.ogay.wta.core.network.ApiResult
import cn.ogay.wta.core.network.OkHttpTransport
import cn.ogay.wta.core.network.RetryPolicy
import cn.ogay.wta.input.TouchMode
import cn.ogay.wta.input.TouchSignal
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ChestRepositoryTest {
    @Test
    fun openChestSubmitsGrossClicksReconcilesConcurrentTouchesAndStartsCooldown() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        var elapsed = 1_000L
        val session = signedInSession(UserProfile(id = 7, nickname = "Rover", totalClickCount = 1_200, totalClickConsume = 100))
        val clickStore = ClickStore(memoryPrefs())
        val clickSync = ClickSync(session, clickStore, WriteGate()) { emptyFlow() }
        val input = MutableSharedFlow<TouchSignal>(extraBufferCapacity = 16)
        val syncJob = launch(dispatcher) {
            clickSync.run(requireNotNull(session.clickOwner()), TouchMode.WINDOW, input)
        }
        input.emit(TouchSignal.Ready)
        // 50 local touches -> gross = 1250, available = 1150
        repeat(50) { input.emit(TouchSignal.Down) }
        assertEquals(1_250L, clickSync.state.value.totals?.gross)

        val collectionApi = FakeBagCollectionApi(
            listOf(BagAsset(assetId = 55, assetType = "accessory", assetName = "Old", quantity = 1)),
        )
        val collectionRepo = CollectionRepository(
            api = collectionApi,
            writeGate = WriteGate(),
            profileProvider = { session.profile.value },
            onAuthFailure = { session.invalidateCurrentSession() },
            catalogProvider = { null },
            ioDispatcher = dispatcher,
        )
        collectionRepo.load(force = true)

        val apiStarted = CompletableDeferred<Unit>()
        val apiRelease = CompletableDeferred<Unit>()
        val chestApi = object : ChestApi {
            var lastPlace: ChestPlace? = null
            var lastClickNum: Long? = null
            override suspend fun openChest(place: ChestPlace, clickNum: Long): ApiResult<ChestOpenResult> {
                lastPlace = place
                lastClickNum = clickNum
                apiStarted.complete(Unit)
                apiRelease.await()
                return ApiResult.Success(
                    ChestOpenResult(
                        place = place,
                        assetId = 55,
                        assetName = "Old",
                        assetType = "accessory",
                        rarity = "rare",
                        clickConsume = 1_000L,
                        leftNextTimeMs = null,
                        rightNextTimeMs = null,
                    ),
                )
            }
        }
        val clock = serverClock { elapsed }.apply { record(1_700_000_000_000L) }
        val repo = ChestRepository(
            api = chestApi,
            sessionManager = session,
            clickSync = clickSync,
            collectionRepository = collectionRepo,
            serverClock = clock,
            catalogProvider = { null },
            writeGate = WriteGate(),
            ioDispatcher = dispatcher,
            monotonicClock = { elapsed },
            wallClock = { 1_700_000_000_000L },
        )

        val openDeferred = launch(dispatcher) {
            val result = repo.openChest(ChestPlace.LEFT)
            val reward = (result as ApiResult.Success).value
            assertEquals(true, reward.isDuplicate)
            assertEquals(55, reward.assetId)
            assertEquals(1_000L, reward.clickConsume)
        }
        apiStarted.await()
        // 3 more physical touches while the HTTP call is in-flight must NOT be lost or double-counted.
        repeat(3) { input.emit(TouchSignal.Down) }
        apiRelease.complete(Unit)
        openDeferred.join()

        assertEquals(ChestPlace.LEFT, chestApi.lastPlace)
        assertEquals(1_250L, chestApi.lastClickNum)
        assertEquals(1_250L, session.profile.value?.totalClickCount)
        assertEquals(1_100L, session.profile.value?.totalClickConsume)
        assertEquals(ClickTotals(confirmed = 1_250L, gross = 1_253L, attempted = 0L), clickSync.state.value.totals)
        assertEquals(2, collectionApi.bagReads)
        val snap = repo.snapshot(elapsed)
        assertFalse(snap.left.ready)
        assertEquals(ChestRules.COOLDOWN_MS, snap.left.remainingMs)
        assertTrue(snap.right.ready)

        syncJob.cancel()
    }

    @Test
    fun rejectsInsufficientClicksAndCooldownLocallyWithoutApiCall() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val session = signedInSession(
            UserProfile(
                id = 1,
                totalClickCount = 900,
                totalClickConsume = 0,
                leftTreasureChest = 1_700_000_010_000L,
            ),
        )
        var calls = 0
        val chestApi = object : ChestApi {
            override suspend fun openChest(place: ChestPlace, clickNum: Long): ApiResult<ChestOpenResult> {
                calls++
                error("should not call API")
            }
        }
        val repo = ChestRepository(
            api = chestApi,
            sessionManager = session,
            clickSync = ClickSync(session, ClickStore(memoryPrefs()), WriteGate()) { emptyFlow() },
            collectionRepository = CollectionRepository(
                api = FakeBagCollectionApi(emptyList()),
                writeGate = WriteGate(),
                profileProvider = { session.profile.value },
                onAuthFailure = {},
                catalogProvider = { null },
                ioDispatcher = dispatcher,
            ),
            serverClock = serverClock { 0L }.apply { record(1_700_000_000_000L) },
            catalogProvider = { null },
            writeGate = WriteGate(),
            ioDispatcher = dispatcher,
            monotonicClock = { 0L },
        )

        val cooldown = repo.openChest(ChestPlace.LEFT) as ApiResult.Failure
        assertEquals(ApiCodes.CHEST_COOLDOWN, cooldown.error.code)
        val insufficient = repo.openChest(ChestPlace.RIGHT) as ApiResult.Failure
        assertEquals(ApiCodes.CHEST_INSUFFICIENT_CLICKS, insufficient.error.code)
        assertEquals(0, calls)
    }

    @Test
    fun handlesAuthFailureUnknownOutcomeAndCooldownResync() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val authApi = FakeAuthApi(UserProfile(id = 1, totalClickCount = 5_000, totalClickConsume = 0))
        val session = SessionManager(MemorySessionStore(), authApi, SessionTokenHolder())
        session.signInWithToken("tok")
        val collectionApi = FakeBagCollectionApi(emptyList())
        val collectionRepo = CollectionRepository(
            api = collectionApi,
            writeGate = WriteGate(),
            profileProvider = { session.profile.value },
            onAuthFailure = { session.invalidateCurrentSession() },
            catalogProvider = { null },
            ioDispatcher = dispatcher,
        )
        var nextResult: ApiResult<ChestOpenResult> = ApiResult.Failure(ApiError(ApiErrorKind.TIMEOUT))
        val repo = ChestRepository(
            api = object : ChestApi {
                override suspend fun openChest(place: ChestPlace, clickNum: Long) = nextResult
            },
            sessionManager = session,
            clickSync = ClickSync(session, ClickStore(memoryPrefs()), WriteGate()) { emptyFlow() },
            collectionRepository = collectionRepo,
            serverClock = serverClock { 0L }.apply { record(1_700_000_000_000L) },
            catalogProvider = { null },
            writeGate = WriteGate(),
            ioDispatcher = dispatcher,
            monotonicClock = { 0L },
        )

        // Unknown outcome -> resync profile + bags, keep clicks untouched
        val timeout = repo.openChest(ChestPlace.LEFT) as ApiResult.Failure
        advanceUntilIdle()
        assertEquals(ApiErrorKind.TIMEOUT, timeout.error.kind)
        assertEquals(2, authApi.profileCalls)
        assertEquals(1, collectionApi.bagReads)
        assertEquals(0L, session.profile.value?.totalClickConsume)

        // 70006 -> resync profile
        nextResult = ApiResult.Failure(ApiError(ApiErrorKind.BUSINESS, code = ApiCodes.CHEST_COOLDOWN))
        repo.openChest(ChestPlace.RIGHT)
        advanceUntilIdle()
        assertEquals(3, authApi.profileCalls)

        // Auth failure -> sign out
        nextResult = ApiResult.Failure(ApiError(ApiErrorKind.AUTH, code = 90002))
        repo.openChest(ChestPlace.RIGHT)
        advanceUntilIdle()
        assertTrue(session.state.value is SessionState.SignedOut)
    }

    @Test
    fun accountSwitchClearsLocalDeadlines() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val authApi = FakeAuthApi(UserProfile(id = 1, totalClickCount = 2_000, totalClickConsume = 0))
        val session = SessionManager(MemorySessionStore(), authApi, SessionTokenHolder())
        session.signInWithToken("tok-1")
        val repo = ChestRepository(
            api = object : ChestApi {
                override suspend fun openChest(place: ChestPlace, clickNum: Long): ApiResult<ChestOpenResult> =
                    ApiResult.Success(ChestOpenResult(place, 9, "Item", "emote", "common", 1_000L, null, null))
            },
            sessionManager = session,
            clickSync = ClickSync(session, ClickStore(memoryPrefs()), WriteGate()) { emptyFlow() },
            collectionRepository = CollectionRepository(
                api = FakeBagCollectionApi(emptyList()),
                writeGate = WriteGate(),
                profileProvider = { session.profile.value },
                onAuthFailure = {},
                catalogProvider = { null },
                ioDispatcher = dispatcher,
            ),
            serverClock = serverClock { 0L }.apply { record(1_700_000_000_000L) },
            catalogProvider = { null },
            writeGate = WriteGate(),
            ioDispatcher = dispatcher,
            monotonicClock = { 0L },
        )

        repo.openChest(ChestPlace.LEFT)
        assertFalse(repo.snapshot(0L).left.ready)

        authApi.profile = UserProfile(id = 2, totalClickCount = 2_000, totalClickConsume = 0)
        session.signInWithToken("tok-2")
        assertTrue(repo.snapshot(0L).left.ready)
    }

    private suspend fun signedInSession(profile: UserProfile): SessionManager {
        val session = SessionManager(MemorySessionStore(), FakeAuthApi(profile), SessionTokenHolder())
        session.signInWithToken("tok")
        return session
    }

    private fun serverClock(monotonic: () -> Long): ServerClock = ServerClock(
        apiClient = ApiClient(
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

    private class MemorySessionStore : SessionStore {
        private var current = StoredSession()
        override suspend fun read() = current
        override suspend fun write(session: StoredSession) { current = session }
    }

    private class FakeAuthApi(var profile: UserProfile) : AuthApi {
        var profileCalls = 0
        override suspend fun requestUidCode(playerId: Long): ApiResult<Unit> = ApiResult.Success(Unit)
        override suspend fun loginWithUid(playerId: Long, code: Int): ApiResult<IssuedToken> =
            ApiResult.Success(IssuedToken("tok", null))
        override suspend fun fetchProfile(token: String): ApiResult<UserProfile> {
            profileCalls++
            return ApiResult.Success(profile)
        }
        override suspend fun renewToken(token: String): ApiResult<Long?> = ApiResult.Success(null)
    }

    private class FakeBagCollectionApi(private val bags: List<BagAsset>) : CollectionApi {
        var bagReads = 0
        override suspend fun listBags(): ApiResult<List<BagAsset>> {
            bagReads++
            return ApiResult.Success(bags)
        }
        override suspend fun listPresets(): ApiResult<List<PresetEntry>> = ApiResult.Success(emptyList())
        override suspend fun setFavorite(assetId: Int, favorite: Boolean): ApiResult<Unit> = ApiResult.Success(Unit)
        override suspend fun createPreset(selection: cn.ogay.wta.core.model.AppearanceSelection): ApiResult<Int?> = ApiResult.Success(1)
        override suspend fun updatePreset(presetId: Int, selection: cn.ogay.wta.core.model.AppearanceSelection): ApiResult<Unit> = ApiResult.Success(Unit)
        override suspend fun deletePreset(presetId: Int): ApiResult<Unit> = ApiResult.Success(Unit)
        override suspend fun synthesize(assetIds: List<Int>, sameLevel: Boolean): ApiResult<SynthesisResult> = ApiResult.Success(SynthesisResult(1))
        override suspend fun redeem(code: String): ApiResult<Unit> = ApiResult.Success(Unit)
    }
}
