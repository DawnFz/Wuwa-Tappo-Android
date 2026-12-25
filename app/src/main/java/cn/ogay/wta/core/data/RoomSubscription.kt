package cn.ogay.wta.core.data

import cn.ogay.wta.core.model.ApiCodes
import cn.ogay.wta.core.model.RoomSyncPhase
import cn.ogay.wta.core.model.RoomSyncState
import cn.ogay.wta.core.network.ApiError
import cn.ogay.wta.core.network.ApiErrorKind
import cn.ogay.wta.core.network.RetryPolicy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Tracks the two read-only queries independently, never the transport or leave operation. */
internal class RoomSubscription(
    private val scope: CoroutineScope,
    private val lock: Any,
    private val nextAckId: () -> Int,
    private val send: (String, Int) -> Boolean,
    private val onChange: (RoomSyncState) -> Unit,
) {
    /** The room roster and desktop appearance snapshots have distinct payloads. */
    enum class Feed(val event: String) { Roster("rm"), Desktop("rd") }

    /** Only the latest attempt may deliver data or schedule another retry. */
    private class Query(val feed: Feed) {
        var phase = RoomSyncPhase.Pending
        var attempts = 0
        var ackId: Int? = null
        var timer: Job? = null
        var error: ApiError? = null

        /** Invalidate both the current acknowledgement and its timeout or backoff. */
        fun cancel() {
            timer?.cancel()
            timer = null
            ackId = null
        }
    }

    private val policy = RetryPolicy()
    private val roster = Query(Feed.Roster)
    private val desktop = Query(Feed.Desktop)
    private val queries = listOf(roster, desktop)
    private var active = false

    /** Start a fresh generation on a newly connected transport. */
    fun start() = synchronized(lock) {
        active = true
        queries.forEach(::restart)
        publish()
    }

    /** Invalidate timers before detaching a socket; a failed leave can still offer manual recovery. */
    fun stop(leaving: Boolean = false) = synchronized(lock) {
        active = false
        queries.forEach { query ->
            query.cancel()
            if (leaving && query.phase == RoomSyncPhase.Pending) query.phase = RoomSyncPhase.Failed
        }
        if (leaving) publish()
    }

    /** A refused or timed-out leave permits explicit refresh again, without an automatic resend. */
    fun resumeAfterFailedLeave() = synchronized(lock) {
        active = true
    }

    /** Retry failed reads only. A successful but incomplete desktop list may be requested again. */
    fun retryFailed(incompleteDesktop: Boolean) = synchronized(lock) {
        if (!active) return@synchronized
        val retry = queries.filter {
            it.phase == RoomSyncPhase.Failed || (it === desktop && incompleteDesktop && it.phase == RoomSyncPhase.Ready)
        }
        if (retry.isNotEmpty()) {
            retry.forEach(::restart)
            publish()
        }
    }

    /** Do not trust a roster from an earlier connection or during a refresh. */
    val rosterReady: Boolean
        get() = synchronized(lock) { active && roster.phase == RoomSyncPhase.Ready }

    /** Reconcile a room write without restarting the desktop feed or repeating the write. */
    fun refreshRoster() = synchronized(lock) {
        if (!active || roster.phase == RoomSyncPhase.Pending) return@synchronized
        restart(roster)
        publish()
    }

    /** Decode only live acknowledgements, so a superseded reply cannot overwrite newer data. */
    fun acknowledge(id: Int, consume: (Feed) -> ApiError?) = synchronized(lock) {
        val query = queries.firstOrNull { it.ackId == id } ?: return@synchronized
        val error = consume(query.feed)
        // A matching terminal error may have stopped the whole subscription while decoding it.
        if (!active || query.ackId != id) return@synchronized
        if (error == null) succeed(query) else fail(query, error)
        publish()
    }

    /** An independent desktop list event can satisfy the pending read in lieu of its ack. */
    fun desktopReceived() = synchronized(lock) {
        if (active && desktop.phase != RoomSyncPhase.Ready) {
            succeed(desktop)
            publish()
        }
    }

    /** Reset only this query's retry budget. */
    private fun restart(query: Query) {
        query.cancel()
        query.phase = RoomSyncPhase.Pending
        query.attempts = 0
        query.error = null
        request(query)
    }

    /** Reserve the id before sending, and arm a deadline even if the peer stays silent. */
    private fun request(query: Query) {
        query.attempts++
        val id = nextAckId()
        query.ackId = id
        if (!send(query.feed.event, id)) {
            fail(query, ApiError(ApiErrorKind.NETWORK, detail = "房间资料请求发送失败"))
            return
        }
        schedule(query, ACK_TIMEOUT_MS) {
            fail(query, ApiError(ApiErrorKind.TIMEOUT, detail = "房间资料同步超时"))
        }
    }

    /** Drop all retry state after a usable response. */
    private fun succeed(query: Query) {
        query.cancel()
        query.phase = RoomSyncPhase.Ready
        query.error = null
    }

    /** Preserve wire errors for display; use the shared delay policy for these safe reads only. */
    private fun fail(query: Query, error: ApiError) {
        query.cancel()
        query.error = error
        val kind = when {
            error.code == ApiCodes.RATE_LIMITED -> ApiErrorKind.RATE_LIMITED
            error.kind == ApiErrorKind.PARSE -> ApiErrorKind.TRANSIENT
            else -> error.kind
        }
        val wait = policy.retryDelayMillis(error.copy(kind = kind), query.attempts)
        if (wait == null) {
            query.phase = RoomSyncPhase.Failed
        } else {
            schedule(query, wait) { request(query) }
        }
    }

    /** Check cancellation under the socket lock: cancellation may race a resumed delay. */
    private fun schedule(query: Query, wait: Long, action: () -> Unit) {
        query.timer = scope.launch {
            delay(wait)
            synchronized(lock) {
                if (!isActive || !active) return@synchronized
                query.timer = null
                action()
                publish()
            }
        }
    }

    /** Expose a single coherent state including any outstanding read error. */
    private fun publish() {
        onChange(RoomSyncState(roster.phase, desktop.phase, roster.error ?: desktop.error))
    }

    private companion object {
        const val ACK_TIMEOUT_MS = 5_000L
    }
}
