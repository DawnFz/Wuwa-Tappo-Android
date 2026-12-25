package cn.ogay.wta.core.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RetryPolicyTest {
    private val policy = RetryPolicy(
        maxAttempts = 3,
        networkBaseDelayMs = 750,
        rateLimitBaseDelayMs = 5_000,
        maxDelayMs = 20_000,
    )

    @Test
    fun networkFailuresBackOffExponentiallyWithoutExceedingAttempts() {
        val error = ApiError(ApiErrorKind.NETWORK)
        assertEquals(750L, policy.retryDelayMillis(error, 1))
        assertEquals(1_500L, policy.retryDelayMillis(error, 2))
        assertNull(policy.retryDelayMillis(error, 3))
    }

    @Test
    fun rateLimitsWaitLongerThanNetworkFailures() {
        val error = ApiError(ApiErrorKind.RATE_LIMITED)
        assertEquals(5_000L, policy.retryDelayMillis(error, 1))
        assertEquals(10_000L, policy.retryDelayMillis(error, 2))
        assertNull(policy.retryDelayMillis(error, 3))
    }

    @Test
    fun nonTransientErrorsAreNotRetried() {
        assertNull(policy.retryDelayMillis(ApiError(ApiErrorKind.AUTH), 1))
        assertNull(policy.retryDelayMillis(ApiError(ApiErrorKind.BUSINESS), 1))
        assertNull(policy.retryDelayMillis(ApiError(ApiErrorKind.HTTP), 1))
    }

    @Test
    fun delayIsCapped() {
        val wide = RetryPolicy(
            maxAttempts = 5,
            networkBaseDelayMs = 8_000,
            rateLimitBaseDelayMs = 30_000,
            maxDelayMs = 20_000,
        )
        assertEquals(16_000L, wide.retryDelayMillis(ApiError(ApiErrorKind.NETWORK), 2))
        assertEquals(20_000L, wide.retryDelayMillis(ApiError(ApiErrorKind.NETWORK), 3))
        assertEquals(20_000L, wide.retryDelayMillis(ApiError(ApiErrorKind.RATE_LIMITED), 1))
    }

    @Test
    fun singleAttemptPoliciesNeverRetry() {
        val single = RetryPolicy(maxAttempts = 1)
        assertNull(single.retryDelayMillis(ApiError(ApiErrorKind.NETWORK), 1))
    }
}
