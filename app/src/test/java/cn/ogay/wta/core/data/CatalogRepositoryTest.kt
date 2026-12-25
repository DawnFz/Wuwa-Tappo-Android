package cn.ogay.wta.core.data

import cn.ogay.wta.core.model.AssetType
import cn.ogay.wta.core.model.BagAsset
import cn.ogay.wta.core.model.Catalog
import cn.ogay.wta.core.model.CatalogItem
import cn.ogay.wta.core.network.ApiError
import cn.ogay.wta.core.network.ApiErrorKind
import cn.ogay.wta.core.network.ApiResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

@OptIn(ExperimentalCoroutinesApi::class)
class CatalogRepositoryTest {
    @Test
    fun ensureLoadedFetchesCachesAndReusesMemory() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val remote = FakeRemote()
        val cache = FakeCache()
        val repository = CatalogRepository(remote, cache, dispatcher)

        val first = repository.ensureLoaded()
        val second = repository.ensureLoaded()

        assertTrue(first is ApiResult.Success)
        assertTrue(second is ApiResult.Success)
        assertEquals(1, remote.calls)
        assertEquals(1, cache.writes)
        assertEquals(sampleCatalog(), cache.value)
        assertNotNull(repository.catalog)
    }

    @Test
    fun ensureLoadedUsesDiskCacheWithoutNetwork() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val remote = FakeRemote()
        val cache = FakeCache(value = sampleCatalog())
        val repository = CatalogRepository(remote, cache, dispatcher)

        val result = repository.ensureLoaded()

        assertTrue(result is ApiResult.Success)
        assertEquals(0, remote.calls)
        assertEquals(1, cache.reads)
        assertEquals(sampleCatalog(), repository.catalog)
    }

    @Test
    fun concurrentEnsureLoadedCallsShareOneRemoteFetch() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val remote = FakeRemote(onFetch = {
            started.complete(Unit)
            release.await()
        })
        val repository = CatalogRepository(remote, FakeCache(), dispatcher)

        val calls = List(6) { async { repository.ensureLoaded() } }
        started.await()
        release.complete(Unit)
        val results = calls.awaitAll()

        assertTrue(results.all { it is ApiResult.Success })
        assertEquals(1, remote.calls)
    }

    @Test
    fun failedRefreshKeepsExistingCatalog() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val remote = FakeRemote()
        val repository = CatalogRepository(remote, FakeCache(), dispatcher)
        assertTrue(repository.ensureLoaded() is ApiResult.Success)
        val previous = repository.catalog
        remote.response = ApiResult.Failure(ApiError(ApiErrorKind.NETWORK, detail = "offline"))

        val result = repository.refresh()

        assertTrue(result is ApiResult.Failure)
        assertEquals(previous, repository.catalog)
        assertEquals(2, remote.calls)
    }

    /** Readers of one published catalog must share its index, without relying on a timestamp key. */
    @Test
    fun oneIndexAcrossReadersAndChangedContentAtTheSameTimestamp() = runTest {
        val old = sampleCatalog(7)
        val remote = FakeRemote()
        val repository = autoRefreshingRepository(remote, FakeCache(old))
        assertEquals(null, repository.index.value)
        val readers = List(16) { async { (repository.ensureLoaded() as ApiResult.Success).value.index } }.awaitAll()
        val published = readers.first()
        readers.forEach { assertSame(published, it) }
        assertSame(published, repository.index.value)
        assertSame(old, published.catalog)
        remote.response = ApiResult.Success(old.copy())
        assertEquals(remote.response, repository.refresh())
        assertSame(published, repository.index.value)

        advanceTimeBy(30_000L)
        val replacement = sampleCatalog(8)
        remote.response = ApiResult.Success(replacement)
        assertEquals(remote.response, repository.refresh())
        val updated = requireNotNull(repository.index.value)
        assertSame(replacement.index, updated)
        assertEquals(null, updated.character(7))
        assertEquals(8, updated.character(8)?.assetId)
        assertEquals(7, published.character(7)?.assetId)
        assertEquals(2, remote.calls)
    }

    /** Populating the runtime index must not change the disk schema or survive a copy. */
    @Test
    fun derivedIndexIsNotSerializedOrSharedAcrossCopies() {
        val original = sampleCatalog(4)
        val index = original.index
        val json = kotlinx.serialization.json.Json
        val encoded = json.encodeToString(Catalog.serializer(), original)
        assertTrue("index" !in encoded)
        val restored = json.decodeFromString(Catalog.serializer(), encoded)
        assertEquals(original, restored)
        assertSame(restored, restored.index.catalog)
        assertTrue(restored.index !== index)
        assertEquals(null, original.copy(characters = emptyList()).index.itemById(4))
    }

    /** Disk and memory readers must not queue behind the background network request. */
    @Test
    fun expiredDiskCacheRefreshesOnceWithoutBlockingReaders() = runTest {
        val release = CompletableDeferred<Unit>()
        val remote = FakeRemote(onFetch = { release.await() })
        val old = sampleCatalog(1)
        val cache = FakeCache(old)
        val repository = autoRefreshingRepository(remote, cache)
        advanceTimeBy(24.hours)
        val updated = sampleCatalog(1, 2).copy(fetchedAtEpochMs = old.fetchedAtEpochMs + testScheduler.currentTime)
        remote.response = ApiResult.Success(updated)

        assertEquals(ApiResult.Success(old), withTimeout(1_000L) { repository.ensureLoaded() })
        runCurrent()
        assertEquals(1, remote.calls)
        val readers = List(6) { async { repository.ensureLoaded() } }
        repository.onBagsLoaded(listOf(BagAsset(2)))
        assertTrue(withTimeout(1_000L) { readers.awaitAll() }.all { it == ApiResult.Success(old) })
        assertEquals(old, cache.value)

        release.complete(Unit)
        runCurrent()
        assertEquals(1, remote.calls)
        assertEquals(1, cache.writes)
        assertEquals(updated, cache.value)
        assertEquals(updated, repository.catalog)
    }

    /** Memory hits check age; a failed refresh retains both snapshots and backs off. */
    @Test
    fun expiredMemoryRetainsOldCatalogAndLimitsFailedRetries() = runTest {
        val old = sampleCatalog(1)
        val cache = FakeCache(old)
        val remote = FakeRemote().apply {
            response = ApiResult.Failure(ApiError(ApiErrorKind.NETWORK, detail = "offline"))
        }
        val repository = autoRefreshingRepository(remote, cache)
        repository.ensureLoaded()
        advanceTimeBy(24.hours - 1.minutes)
        repository.ensureLoaded()
        runCurrent()
        assertEquals(0, remote.calls)

        advanceTimeBy(1.minutes)
        repository.ensureLoaded()
        runCurrent()
        assertEquals(1, remote.calls)
        advanceTimeBy(4.minutes)
        repository.onBagsLoaded(listOf(BagAsset(2)))
        assertEquals(ApiResult.Success(old), repository.ensureLoaded())
        runCurrent()
        assertEquals(1, remote.calls)
        assertEquals(old, repository.catalog)
        assertEquals(old, cache.value)
        assertEquals(0, cache.writes)

        advanceTimeBy(1.minutes)
        repository.ensureLoaded()
        runCurrent()
        assertEquals(2, remote.calls)
    }

    /** New assets trigger one early refresh, not one per bag signal or item. */
    @Test
    fun unknownBagIdsRefreshFreshCacheOnceAndUpdateKnownIds() = runTest {
        val remote = FakeRemote()
        val cache = FakeCache(sampleCatalog(1))
        val repository = autoRefreshingRepository(remote, cache)
        repository.ensureLoaded()
        repository.onBagsLoaded(listOf(BagAsset(1), BagAsset(0), BagAsset(-1)))
        runCurrent()
        assertEquals(0, remote.calls)

        val updated = sampleCatalog(1, 2, 3)
        remote.response = ApiResult.Success(updated)
        val bags = listOf(BagAsset(1), BagAsset(2), BagAsset(3))
        repeat(6) { repository.onBagsLoaded(bags) }
        runCurrent()
        assertEquals(1, remote.calls)
        assertEquals(updated, repository.catalog)
        assertEquals(updated, cache.value)

        repository.onBagsLoaded(listOf(BagAsset(4)))
        runCurrent()
        assertEquals(1, remote.calls)
        advanceTimeBy(5.minutes)
        repository.onBagsLoaded(bags)
        runCurrent()
        assertEquals(1, remote.calls)
        repository.onBagsLoaded(listOf(BagAsset(4)))
        runCurrent()
        assertEquals(2, remote.calls)
    }

    /** A room may introduce a new role absent from the local user's inventory. */
    @Test
    fun missingRoomAssetRefreshesIndependentlyOfTheBag() = runTest {
        val remote = FakeRemote().apply { response = ApiResult.Success(sampleCatalog(1, 2)) }
        val repository = autoRefreshingRepository(remote, FakeCache(sampleCatalog(1)))
        repository.ensureLoaded()
        repository.onMissingAsset(1)
        repository.onMissingAsset(0)
        runCurrent()
        assertEquals(0, remote.calls)
        repository.onMissingAsset(2)
        repository.onMissingAsset(2)
        runCurrent()
        assertEquals(1, remote.calls)
        assertEquals(listOf(1, 2), repository.catalog!!.characters.map { it.assetId })
    }

    /** An explicit request must not be suppressed by the automatic refresh cooldown. */
    @Test
    fun explicitRefreshBypassesAutomaticCooldown() = runTest {
        val remote = FakeRemote()
        val repository = autoRefreshingRepository(remote, FakeCache(sampleCatalog(1)))
        repository.ensureLoaded()
        repository.onBagsLoaded(listOf(BagAsset(2)))
        runCurrent()
        assertEquals(1, remote.calls)
        remote.response = ApiResult.Success(sampleCatalog(1, 2))
        assertEquals(remote.response, repository.refresh())
        assertEquals(2, remote.calls)
    }

    /** A tap during an automatic fetch must neither wait nor enqueue another batch. */
    @Test
    fun manualRefreshDoesNotQueueBehindAutomaticRefresh() = runTest {
        val gate = CompletableDeferred<Unit>()
        val remote = FakeRemote(onFetch = { gate.await() })
        val old = sampleCatalog(1)
        val repository = autoRefreshingRepository(remote, FakeCache(old))
        repository.ensureLoaded()
        repository.onMissingAsset(2)
        runCurrent()
        assertEquals(1, remote.calls)

        val busy = withTimeout(1_000L) { repository.refresh() } as ApiResult.Failure
        assertEquals(ApiErrorKind.VALIDATION, busy.error.kind)
        assertEquals(old, repository.catalog)
        gate.complete(Unit)
        runCurrent()
        assertEquals(1, remote.calls)
        assertTrue(repository.refresh() is ApiResult.Success)
        assertEquals(2, remote.calls)
    }

    /** Failed manual requests keep their error and both snapshots, but count against both budgets. */
    @Test
    fun manualRetryWaitsThirtySecondsAndRetainsPreviousCatalog() = runTest {
        val old = sampleCatalog(1)
        val cache = FakeCache(old)
        val failure = ApiResult.Failure(ApiError(ApiErrorKind.HTTP, 10007, 403, "slow", "request"))
        val remote = FakeRemote().apply { response = failure }
        val repository = autoRefreshingRepository(remote, cache)
        repository.ensureLoaded()
        assertEquals(failure, repository.refresh())
        assertEquals(old, cache.value)
        assertEquals(old, repository.catalog)
        assertEquals(0, cache.writes)
        repeat(3) { repository.onMissingAsset(2) }
        runCurrent()
        advanceTimeBy(29_001L)
        val blocked = repository.refresh() as ApiResult.Failure
        assertEquals(ApiErrorKind.VALIDATION, blocked.error.kind)
        assertTrue(blocked.error.displayText().contains("1 秒"))
        assertEquals(1, remote.calls)

        advanceTimeBy(999L)
        val updated = sampleCatalog(1, 2)
        remote.response = ApiResult.Success(updated)
        assertEquals(remote.response, repository.refresh())
        assertEquals(updated, cache.value)
        assertEquals(updated, repository.catalog)
        val repeat = repository.refresh() as ApiResult.Failure
        assertTrue(repeat.error.displayText().contains("30 秒"))
        assertEquals(2, remote.calls)
        assertEquals(1, cache.writes)
    }

    /** Keep the fake wall clock in lockstep with this test's virtual time. */
    private fun TestScope.autoRefreshingRepository(remote: FakeRemote, cache: FakeCache) = CatalogRepository(
        remote = remote,
        cache = cache,
        ioDispatcher = UnconfinedTestDispatcher(testScheduler),
        refreshScope = backgroundScope,
        clock = { 42L + testScheduler.currentTime },
    )

    /** Builds a snapshot with the requested asset identifiers. */
    private fun sampleCatalog(vararg ids: Int): Catalog = Catalog(
        fetchedAtEpochMs = 42L,
        assetsHost = "https://cdn.example",
        characters = ids.map { CatalogItem(it, AssetType.CHARACTER_SKIN, "角色 $it") },
    )

    private class FakeRemote(
        private val onFetch: suspend () -> Unit = {},
    ) : CatalogRemoteSource {
        var calls = 0
        var response: ApiResult<Catalog> = ApiResult.Success(
            Catalog(fetchedAtEpochMs = 42L, assetsHost = "https://cdn.example"),
        )

        override suspend fun fetch(): ApiResult<Catalog> {
            calls++
            onFetch()
            return response
        }
    }

    private class FakeCache(
        var value: Catalog? = null,
    ) : CatalogCache {
        var reads = 0
        var writes = 0

        override suspend fun read(): Catalog? {
            reads++
            return value
        }

        override suspend fun write(catalog: Catalog) {
            writes++
            value = catalog
        }
    }
}
