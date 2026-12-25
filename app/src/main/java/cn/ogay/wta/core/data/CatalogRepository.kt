package cn.ogay.wta.core.data

import cn.ogay.wta.core.model.BagAsset
import cn.ogay.wta.core.model.Catalog
import cn.ogay.wta.core.model.CatalogIndex
import cn.ogay.wta.core.network.ApiError
import cn.ogay.wta.core.network.ApiResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Cache-first catalog repository. Concurrent callers share one load, and a
 * failed refresh keeps the previously loaded catalog available. With an
 * application scope, cache hits can also trigger a non-blocking refresh.
 */
class CatalogRepository(
    private val remote: CatalogRemoteSource,
    private val cache: CatalogCache,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val refreshScope: CoroutineScope? = null,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val mutex = Mutex()
    private var lastFetchAtMs: Long? = null
    private var lastManualFetchAtMs: Long? = null
    private val _index = MutableStateFlow<CatalogIndex?>(null)
    val index: StateFlow<CatalogIndex?> = _index.asStateFlow()
    val catalog: Catalog? get() = index.value?.catalog

    /** Return any usable snapshot without waiting for an in-progress refresh. */
    suspend fun ensureLoaded(): ApiResult<Catalog> = withContext(ioDispatcher) {
        val local = catalog ?: mutex.withLock {
            catalog ?: cache.read()?.let(::publishLocked) ?: return@withContext fetchAndStoreLocked()
        }
        refreshIfNeeded(local)
        ApiResult.Success(local)
    }

    /** Check every successful bag read, including unchanged snapshots after a failed refresh. */
    fun onBagsLoaded(bags: List<BagAsset>) {
        val current = index.value ?: return
        refreshIfNeeded(current.catalog, bags.any { it.assetId > 0 && current.itemById(it.assetId) == null })
    }

    /** A room can show a newly released character or accessory the local player does not own. */
    fun onMissingAsset(assetId: Int) {
        val current = index.value ?: return
        if (assetId > 0 && current.itemById(assetId) == null) refreshIfNeeded(current.catalog, missing = true)
    }

    /** A full fetch covers all missing IDs; never queue another one behind an active request. */
    private fun refreshIfNeeded(snapshot: Catalog, missing: Boolean = false) {
        val scope = refreshScope ?: return
        val age = clock() - snapshot.fetchedAtEpochMs
        if (!missing && age in 0L until MAX_AGE_MS) return

        scope.launch(ioDispatcher) {
            if (!mutex.tryLock()) return@launch
            try {
                if (catalog !== snapshot) return@launch
                if (remainingMs(lastFetchAtMs, REFRESH_INTERVAL_MS) > 0) return@launch
                fetchAndStoreLocked()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Background maintenance is best effort. A later cache hit can retry after the cooldown.
            } finally {
                mutex.unlock()
            }
        }
    }

    /** A manual refresh bypasses the automatic cooldown but never queues behind another fetch. */
    suspend fun refresh(): ApiResult<Catalog> = withContext(ioDispatcher) {
        if (!mutex.tryLock()) return@withContext ApiResult.Failure(ApiError.validation("目录正在加载，请稍后再试"))
        try {
            val remaining = remainingMs(lastManualFetchAtMs, MANUAL_INTERVAL_MS)
            if (remaining > 0) {
                val seconds = (remaining + 999L) / 1_000L
                return@withContext ApiResult.Failure(ApiError.validation("请在 $seconds 秒后再刷新目录"))
            }
            lastManualFetchAtMs = clock()
            fetchAndStoreLocked()
        } finally {
            mutex.unlock()
        }
    }

    /** A backwards wall-clock adjustment must not permanently block either refresh path. */
    private fun remainingMs(last: Long?, intervalMs: Long): Long {
        if (last == null) return 0L
        val elapsed = clock() - last
        return if (elapsed in 0L until intervalMs) intervalMs - elapsed else 0L
    }

    /** Count even a failed fetch against the automatic budget, including a cold start. */
    private suspend fun fetchAndStoreLocked(): ApiResult<Catalog> {
        lastFetchAtMs = clock()
        return when (val result = remote.fetch()) {
            is ApiResult.Failure -> result
            is ApiResult.Success -> {
                cache.write(result.value)
                ApiResult.Success(publishLocked(result.value))
            }
        }
    }

    /** Build on the repository dispatcher before publication; never key by timestamp alone. */
    private fun publishLocked(snapshot: Catalog): Catalog {
        val previous = catalog
        if (previous != null && previous == snapshot) return previous
        _index.value = snapshot.index
        return snapshot
    }

    private companion object {
        val MAX_AGE_MS = 24.hours.inWholeMilliseconds
        val REFRESH_INTERVAL_MS = 5.minutes.inWholeMilliseconds
        val MANUAL_INTERVAL_MS = 30.seconds.inWholeMilliseconds
    }
}
