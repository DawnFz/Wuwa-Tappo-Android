package cn.ogay.wta.core.data

import android.os.SystemClock
import cn.ogay.wta.core.network.ApiClient
import cn.ogay.wta.core.network.ApiError
import cn.ogay.wta.core.network.ApiErrorKind
import cn.ogay.wta.core.network.ApiResult
import cn.ogay.wta.core.network.RequestAuth
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import java.util.concurrent.atomic.AtomicReference

/**
 * Tracks server epoch milliseconds using a monotonic anchor so chest countdowns
 * stay accurate even when the device wall clock is skewed or adjusted.
 */
class ServerClock(
    private val apiClient: ApiClient,
    private val monotonicClock: () -> Long = SystemClock::elapsedRealtime,
) {
    private data class Anchor(val serverEpochMs: Long, val elapsedMs: Long)

    private val syncMutex = Mutex()
    private val anchor = AtomicReference<Anchor?>(null)
    private val _synced = MutableStateFlow(false)
    val synced: StateFlow<Boolean> = _synced.asStateFlow()

    fun record(serverEpochMs: Long?) {
        val value = serverEpochMs ?: return
        if (value <= 0L) return
        anchor.set(Anchor(serverEpochMs = value, elapsedMs = monotonicClock()))
        _synced.value = true
    }

    fun nowMs(): Long? {
        val current = anchor.get() ?: return null
        val elapsed = (monotonicClock() - current.elapsedMs).coerceAtLeast(0L)
        return current.serverEpochMs + elapsed
    }

    suspend fun sync(force: Boolean = false): ApiResult<Long> = syncMutex.withLock {
        if (!force) {
            nowMs()?.let { return@withLock ApiResult.Success(it) }
        }
        when (val result = apiClient.get(PATH_CONFIG, RequestAuth.None, retryable = true)) {
            is ApiResult.Failure -> result
            is ApiResult.Success -> {
                val obj = result.value as? JsonObject
                    ?: return@withLock ApiResult.Failure(
                        ApiError(kind = ApiErrorKind.PARSE, detail = "活动配置响应格式无效"),
                    )
                val serverTime = parseServerTime(obj)
                    ?: return@withLock ApiResult.Failure(
                        ApiError(kind = ApiErrorKind.PARSE, detail = "活动配置缺少服务器时间"),
                    )
                record(serverTime)
                ApiResult.Success(serverTime)
            }
        }
    }

    companion object {
        const val PATH_CONFIG = "/api/common/activity-config"

        internal fun parseServerTime(config: JsonObject): Long? {
            val primitive = config["server_time"] as? JsonPrimitive ?: return null
            val parsed = primitive.longOrNull ?: primitive.contentOrNull?.trim()?.toLongOrNull()
            return parsed?.takeIf { it > 0L }
        }
    }
}
