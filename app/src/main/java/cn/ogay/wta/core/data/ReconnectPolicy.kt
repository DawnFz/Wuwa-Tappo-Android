package cn.ogay.wta.core.data

/**
 * Reconnect delay ladder: 5s, 10s, 20s, 40s, 60s, then 120s for every further
 * attempt. [reset] is called once a socket connects.
 */
class ReconnectPolicy(
    private val delaysMs: List<Long> = DEFAULT_DELAYS_MS,
) {
    private var attempt = 0

    init {
        require(delaysMs.isNotEmpty()) { "delaysMs must not be empty" }
    }

    fun nextDelayMs(): Long {
        val index = attempt.coerceAtMost(delaysMs.lastIndex)
        if (attempt < Int.MAX_VALUE) attempt++
        return delaysMs[index]
    }

    fun reset() {
        attempt = 0
    }

    companion object {
        val DEFAULT_DELAYS_MS: List<Long> = listOf(5_000L, 10_000L, 20_000L, 40_000L, 60_000L, 120_000L)
    }
}
