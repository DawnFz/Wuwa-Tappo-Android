package cn.ogay.wta.core.network

import kotlinx.coroutines.delay

fun interface Sleeper {
    suspend fun sleep(millis: Long)
}

object DefaultSleeper : Sleeper {
    override suspend fun sleep(millis: Long) {
        delay(millis)
    }
}

/**
 * Bounded backoff for transient failures. Rate limits deliberately wait longer
 * because the live service rejected the ninth request in a short burst with
 * 10007 even though earlier requests had succeeded.
 */
class RetryPolicy(
    val maxAttempts: Int = 3,
    val networkBaseDelayMs: Long = 750L,
    val rateLimitBaseDelayMs: Long = 5_000L,
    val maxDelayMs: Long = 20_000L,
) {
    init {
        require(maxAttempts >= 1) { "maxAttempts must be at least 1" }
        require(networkBaseDelayMs >= 0 && rateLimitBaseDelayMs >= 0)
        require(maxDelayMs >= 0)
    }

    fun retryDelayMillis(error: ApiError, failedAttempt: Int): Long? {
        if (failedAttempt >= maxAttempts) return null
        val base = when (error.kind) {
            ApiErrorKind.NETWORK,
            ApiErrorKind.TIMEOUT,
            ApiErrorKind.TRANSIENT,
            -> networkBaseDelayMs

            ApiErrorKind.RATE_LIMITED -> rateLimitBaseDelayMs
            else -> return null
        }
        if (base == 0L) return null
        val shift = (failedAttempt - 1).coerceAtLeast(0).coerceAtMost(30)
        val delay = base * (1L shl shift)
        return delay.coerceAtMost(maxDelayMs)
    }
}

internal suspend fun <T> retryApiCalls(
    retryable: Boolean,
    policy: RetryPolicy,
    sleeper: Sleeper,
    call: suspend () -> ApiResult<T>,
): ApiResult<T> {
    if (!retryable) return call()
    var attempt = 1
    while (true) {
        val result = call()
        if (result !is ApiResult.Failure) return result
        val delayMillis = policy.retryDelayMillis(result.error, attempt) ?: return result
        sleeper.sleep(delayMillis)
        attempt++
    }
}
