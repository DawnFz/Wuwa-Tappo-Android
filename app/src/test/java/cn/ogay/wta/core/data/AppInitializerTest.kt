package cn.ogay.wta.core.data

import cn.ogay.wta.core.model.Catalog
import cn.ogay.wta.core.model.UserProfile
import cn.ogay.wta.core.network.ApiError
import cn.ogay.wta.core.network.ApiErrorKind
import cn.ogay.wta.core.network.ApiResult
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AppInitializerTest {
    private val now = 1_700_000_000_000L
    private val profile = UserProfile(
        id = 1,
        nickname = "tester",
        playerId = "123456789",
    )

    @Test
    fun initializeDoesNotFetchProfileAgainAfterSignIn() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val auth = FakeAuthApi()
        val session = SessionManager(
            store = FakeStore(),
            authApi = auth,
            tokenHolder = SessionTokenHolder(),
            clock = { now },
        )
        assertTrue(session.signInWithUid(123456789, 123456) is ApiResult.Success)
        val remote = FakeRemote()
        val collections = FakeCollectionLoader()
        val initializer = AppInitializer(
            sessionManager = session,
            catalogRepository = CatalogRepository(remote, FakeCache(), dispatcher),
            collectionLoader = collections,
        )

        initializer.initialize()

        assertTrue(initializer.state.value is InitializationState.Ready)
        assertEquals(1, auth.fetchCalls)
        assertEquals(1, remote.calls)
        assertEquals(1, collections.loadCalls)
        assertFalse(collections.lastForce)
    }

    @Test
    fun retryRunsAgainAfterCatalogFailure() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val auth = FakeAuthApi()
        val session = SessionManager(
            store = FakeStore(),
            authApi = auth,
            tokenHolder = SessionTokenHolder(),
            clock = { now },
        )
        assertTrue(session.signInWithUid(123456789, 123456) is ApiResult.Success)
        val remote = FakeRemote(
            response = ApiResult.Failure(ApiError(ApiErrorKind.NETWORK, detail = "offline")),
        )
        val collections = FakeCollectionLoader()
        val initializer = AppInitializer(
            sessionManager = session,
            catalogRepository = CatalogRepository(remote, FakeCache(), dispatcher),
            collectionLoader = collections,
        )

        initializer.initialize()
        assertTrue(initializer.state.value is InitializationState.Failed)
        assertEquals(1, remote.calls)
        assertEquals(0, collections.loadCalls)

        remote.response = ApiResult.Success(
            Catalog(fetchedAtEpochMs = 1L, assetsHost = "https://cdn.example"),
        )
        initializer.retry()

        assertTrue(initializer.state.value is InitializationState.Ready)
        assertEquals(2, remote.calls)
        assertEquals(1, auth.fetchCalls)
        assertEquals(1, collections.loadCalls)
        assertTrue(collections.lastForce)
    }

    @Test
    fun resetAllowsInitializationAgainUsingCachedProfileAndCatalog() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val auth = FakeAuthApi()
        val session = SessionManager(
            store = FakeStore(),
            authApi = auth,
            tokenHolder = SessionTokenHolder(),
            clock = { now },
        )
        assertTrue(session.signInWithUid(123456789, 123456) is ApiResult.Success)
        val remote = FakeRemote()
        val collections = FakeCollectionLoader()
        val initializer = AppInitializer(
            sessionManager = session,
            catalogRepository = CatalogRepository(remote, FakeCache(), dispatcher),
            collectionLoader = collections,
        )
        initializer.initialize()
        assertTrue(initializer.state.value is InitializationState.Ready)

        initializer.reset()

        assertTrue(initializer.state.value is InitializationState.Idle)
        initializer.initialize()
        assertTrue(initializer.state.value is InitializationState.Ready)
        assertEquals(1, auth.fetchCalls)
        assertEquals(1, remote.calls)
        assertEquals(2, collections.loadCalls)
    }

    private class FakeStore : SessionStore {
        var stored = StoredSession()

        override suspend fun read(): StoredSession = stored

        override suspend fun write(session: StoredSession) {
            stored = session
        }
    }

    private class FakeAuthApi : AuthApi {
        var fetchCalls = 0

        override suspend fun requestUidCode(playerId: Long): ApiResult<Unit> =
            ApiResult.Success(Unit)

        override suspend fun loginWithUid(playerId: Long, code: Int): ApiResult<IssuedToken> =
            ApiResult.Success(
                IssuedToken(
                    token = "token",
                    expireAtMs = System.currentTimeMillis() + TokenPolicy.DAY_MS * 30,
                ),
            )

        override suspend fun fetchProfile(token: String): ApiResult<UserProfile> {
            fetchCalls++
            return ApiResult.Success(
                UserProfile(id = 1, nickname = "tester", playerId = "123456789"),
            )
        }

        override suspend fun renewToken(token: String): ApiResult<Long?> = ApiResult.Success(null)
    }

    private class FakeRemote(
        var response: ApiResult<Catalog> = ApiResult.Success(
            Catalog(fetchedAtEpochMs = 1L, assetsHost = "https://cdn.example"),
        ),
    ) : CatalogRemoteSource {
        var calls = 0

        override suspend fun fetch(): ApiResult<Catalog> {
            calls++
            return response
        }
    }

    private class FakeCache : CatalogCache {
        override suspend fun read(): Catalog? = null

        override suspend fun write(catalog: Catalog) = Unit
    }

    private class FakeCollectionLoader : CollectionLoader {
        var loadCalls = 0
        var lastForce = false

        override suspend fun load(force: Boolean): CollectionState {
            loadCalls++
            lastForce = force
            return CollectionState(attempted = true)
        }
    }
}
