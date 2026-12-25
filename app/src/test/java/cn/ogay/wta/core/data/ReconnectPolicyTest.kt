package cn.ogay.wta.core.data

import org.junit.Assert.assertEquals
import org.junit.Test

class ReconnectPolicyTest {
    @Test
    fun delaysFollowTheProtocolLadderAndRepeatTheLastStep() {
        val policy = ReconnectPolicy()
        val delays = List(9) { policy.nextDelayMs() }

        assertEquals(
            listOf(5_000L, 10_000L, 20_000L, 40_000L, 60_000L, 120_000L, 120_000L, 120_000L, 120_000L),
            delays,
        )
    }

    @Test
    fun resetStartsFromTheFirstDelayAgain() {
        val policy = ReconnectPolicy()
        repeat(3) { policy.nextDelayMs() }

        policy.reset()

        assertEquals(5_000L, policy.nextDelayMs())
    }
}
