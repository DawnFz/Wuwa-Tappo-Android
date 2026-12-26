package cn.ogay.wta.core.data

import cn.ogay.wta.core.network.ApiError
import cn.ogay.wta.core.network.ApiErrorKind
import cn.ogay.wta.core.network.ApiResult
import cn.ogay.wta.core.network.PublicJsonClient
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException

/**
 * Checks for app updates via the Cloudflare Worker endpoint with GitHub Releases
 * API fallback. Uses [PublicJsonClient] so no session token is ever transmitted.
 */
class AppUpdateChecker(
    private val publicJsonClient: PublicJsonClient,
    private val appSettingsStore: AppSettingsStore,
    private val endpoints: List<String> = listOf(
        AppUpdateRules.DEFAULT_UPDATE_URL,
        AppUpdateRules.FALLBACK_UPDATE_URL,
    ),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clock: () -> Long = System::currentTimeMillis,
    private val autoCheckIntervalMs: Long = AUTO_CHECK_INTERVAL_MS,
    private val manualCacheIntervalMs: Long = MANUAL_CACHE_INTERVAL_MS,
) {
    private val mutex = Mutex()
    private var cachedInfo: AppUpdateInfo? = null
    private var cachedAtMs: Long = 0L

    suspend fun checkAuto(currentVersion: String?): AppUpdateInfo? = withContext(ioDispatcher) {
        if (!mutex.tryLock()) return@withContext null
        try {
            val now = clock()
            val last = try {
                appSettingsStore.lastUpdateCheckMs.first()
            } catch (_: IOException) {
                0L
            }
            if (last > 0L && now - last in 0L until autoCheckIntervalMs) {
                return@withContext null
            }
            val fetched = fetchFirstSuccess()
            val info = (fetched as? ApiResult.Success)?.value ?: return@withContext null
            cachedInfo = info
            cachedAtMs = clock()
            recordCheckTime(cachedAtMs)
            val ignored = try {
                appSettingsStore.ignoredUpdateVersion.first()
            } catch (_: IOException) {
                ""
            }
            if (info.version == ignored) return@withContext null
            if (AppUpdateRules.isNewer(info.version, currentVersion)) info else null
        } finally {
            mutex.unlock()
        }
    }

    suspend fun checkManual(currentVersion: String?): UpdateCheckResult = withContext(ioDispatcher) {
        mutex.withLock {
            val now = clock()
            val cached = cachedInfo
            if (cached != null && now - cachedAtMs in 0L until manualCacheIntervalMs) {
                return@withLock toManualResult(cached, currentVersion)
            }
            when (val fetched = fetchFirstSuccess()) {
                is ApiResult.Failure -> UpdateCheckResult.Failed(fetched.error)
                is ApiResult.Success -> {
                    val info = fetched.value
                    val checkedAt = clock()
                    cachedInfo = info
                    cachedAtMs = checkedAt
                    recordCheckTime(checkedAt)
                    toManualResult(info, currentVersion)
                }
            }
        }
    }

    private fun toManualResult(info: AppUpdateInfo, currentVersion: String?): UpdateCheckResult =
        if (AppUpdateRules.isNewer(info.version, currentVersion)) {
            UpdateCheckResult.Available(info)
        } else {
            UpdateCheckResult.UpToDate(info.version)
        }

    suspend fun ignoreVersion(version: String) {
        try {
            appSettingsStore.setIgnoredUpdateVersion(version)
        } catch (_: IOException) {
            // Non-fatal local preference write.
        }
    }

    private suspend fun fetchFirstSuccess(): ApiResult<AppUpdateInfo> {
        var lastError: ApiError = ApiError(kind = ApiErrorKind.LOCAL, detail = "未配置更新源")
        for (url in endpoints) {
            when (val result = publicJsonClient.getJson(url)) {
                is ApiResult.Success -> {
                    val parsed = AppUpdateRules.parseResponse(result.value)
                    if (parsed != null) return ApiResult.Success(parsed)
                    lastError = ApiError(kind = ApiErrorKind.PARSE, detail = "更新信息格式无效")
                }

                is ApiResult.Failure -> {
                    lastError = result.error
                }
            }
        }
        return ApiResult.Failure(lastError)
    }

    private suspend fun recordCheckTime(epochMs: Long) {
        try {
            appSettingsStore.setLastUpdateCheckMs(epochMs)
        } catch (_: IOException) {
            // Non-fatal timestamp write.
        }
    }

    companion object {
        const val AUTO_CHECK_INTERVAL_MS = 12L * 60L * 60L * 1_000L
        const val MANUAL_CACHE_INTERVAL_MS = 60L * 1_000L
    }
}
