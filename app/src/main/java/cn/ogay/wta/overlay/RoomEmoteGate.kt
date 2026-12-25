package cn.ogay.wta.overlay

/** Limit automatic room messages without throttling the local animation or explicit menu selections. */
internal class RoomEmoteGate {
    private var nextAutomaticMs = 0L

    /** Use elapsed time: adjusting the wall clock must not queue or replay skipped emotes. */
    fun allow(nowMs: Long, automatic: Boolean): Boolean {
        if (!automatic) return true
        if (nowMs < nextAutomaticMs) return false
        nextAutomaticMs = nowMs + 1_000L
        return true
    }
}
