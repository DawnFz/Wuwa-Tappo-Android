package cn.ogay.wta.core.data

import cn.ogay.wta.core.model.RoomConnectionState
import cn.ogay.wta.core.model.RoomMember
import cn.ogay.wta.core.model.RoomSyncPhase
import cn.ogay.wta.core.model.RoomSyncState
import cn.ogay.wta.core.model.RoomUiState
import cn.ogay.wta.core.network.ApiError
import cn.ogay.wta.core.network.ApiErrorKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Exercise timer boundaries and public-state gating without a real transport. */
@OptIn(ExperimentalCoroutinesApi::class)
class RoomSubscriptionTest {
    /** Three attempts per missing feed, with a fresh budget only after explicit retry. */
    @Test
    fun missingDesktopBacksOffStopsAndRecoversManually() = runTest {
        val peer = Peer(this)
        val sync = peer.subscription
        sync.start()
        sync.acknowledge(0) { null }
        advanceTimeBy(5_750)
        assertEquals(listOf("rm", "rd"), peer.sent)
        runCurrent()
        assertEquals(listOf("rm", "rd", "rd"), peer.sent)
        advanceTimeBy(6_500)
        assertEquals(3, peer.sent.size)
        runCurrent()
        assertEquals(4, peer.sent.size)
        advanceUntilIdle()
        assertEquals(listOf("rm", "rd", "rd", "rd"), peer.sent)
        assertEquals(RoomSyncPhase.Ready, peer.state.roster)
        assertEquals(RoomSyncPhase.Failed, peer.state.desktop)
        assertEquals(ApiErrorKind.TIMEOUT, peer.state.error?.kind)

        repeat(2) { sync.retryFailed(incompleteDesktop = false) }
        assertEquals(5, peer.sent.size)
        assertEquals(RoomSyncPhase.Pending, peer.state.desktop)
        sync.acknowledge(4) { null }
        advanceUntilIdle()
        assertEquals(RoomSyncPhase.Ready, peer.state.desktop)
        assertNull(peer.state.error)
        assertEquals(5, peer.sent.size)
    }

    /** A retry timer must not fire on the next connection or accept a retired id. */
    @Test
    fun stopDuringBackoffInvalidatesTimersAndOldAcks() = runTest {
        val peer = Peer(this)
        val sync = peer.subscription
        sync.start()
        val error = ApiError(ApiErrorKind.BUSINESS, code = 10007, serverMessage = "Access forbidden", requestId = "test")
        sync.acknowledge(0) { error }
        assertEquals(error, peer.state.error)
        advanceTimeBy(4_999)
        assertEquals(2, peer.sent.size)
        sync.stop()
        sync.start()
        sync.acknowledge(1) { throw AssertionError("Stale desktop reply was decoded") }
        assertEquals(RoomSyncPhase.Pending, peer.state.desktop)
        sync.acknowledge(2) { null }
        sync.acknowledge(3) { null }
        advanceUntilIdle()
        assertEquals(listOf("rm", "rd", "rm", "rd"), peer.sent)
        assertEquals(RoomSyncPhase.Ready, peer.state.roster)
        assertEquals(RoomSyncPhase.Ready, peer.state.desktop)
        assertNull(peer.state.error)
    }

    /** Ordinary business failures retain their server diagnostics and need explicit user action. */
    @Test
    fun businessErrorDoesNotRetryUntilRequested() = runTest {
        val peer = Peer(this)
        val sync = peer.subscription
        sync.start()
        val rejected = ApiError(ApiErrorKind.BUSINESS, code = 80004, serverMessage = "Missing room", requestId = "r")
        sync.acknowledge(0) { rejected }
        sync.acknowledge(1) { null }
        advanceUntilIdle()
        assertEquals(listOf("rm", "rd"), peer.sent)
        assertEquals(RoomSyncPhase.Failed, peer.state.roster)
        assertEquals(rejected, peer.state.error)
        sync.retryFailed(incompleteDesktop = false)
        assertEquals(listOf("rm", "rd", "rm"), peer.sent)
        sync.acknowledge(2) { null }
        assertEquals(RoomSyncPhase.Ready, peer.state.roster)
        assertNull(peer.state.error)
    }

    /** A list push can complete a read after an unusable acknowledgement. */
    @Test
    fun desktopPushCancelsPendingBackoffWithoutTouchingRoster() = runTest {
        val peer = Peer(this)
        val sync = peer.subscription
        sync.start()
        sync.acknowledge(1) { ApiError(ApiErrorKind.PARSE) }
        sync.desktopReceived()
        assertEquals(RoomSyncPhase.Pending, peer.state.roster)
        assertEquals(RoomSyncPhase.Ready, peer.state.desktop)
        sync.acknowledge(0) { null }
        advanceUntilIdle()
        assertEquals(listOf("rm", "rd"), peer.sent)
        assertNull(peer.state.error)
    }

    /** Ownership is unusable until this transport has delivered the current room roster. */
    @Test
    fun unknownOrStaleOwnerCannotChangeVisibility() {
        val pending = RoomUiState(
            roomNo = "12345",
            selfUid = 10,
            ownerUid = 10,
            isPublic = false,
            members = listOf(RoomMember(10, isOwner = true)),
            connection = RoomConnectionState.Connected,
        )
        assertFalse(pending.canSetPublic)
        val ready = pending.copy(sync = RoomSyncState(roster = RoomSyncPhase.Ready))
        assertTrue(ready.canSetPublic)
        assertFalse(ready.copy(isPublic = null).canSetPublic)
        assertFalse(ready.copy(members = emptyList()).canSetPublic)
        assertFalse(ready.copy(ownerUid = 0).canSetPublic)
        assertFalse(ready.copy(selfUid = 0).canSetPublic)
        assertFalse(ready.copy(ownerUid = 20).canSetPublic)
        assertFalse(ready.copy(connection = RoomConnectionState.Reconnecting).canSetPublic)
        assertFalse(ready.copy(roomNo = null).canSetPublic)
    }

    /** Online members with no received appearance retain a local resync affordance. */
    @Test
    fun partialDesktopAllowsRetryButOfflineAndSelfDoNot() {
        val ready = RoomUiState(
            roomNo = "12345",
            selfUid = 10,
            connection = RoomConnectionState.Connected,
            sync = RoomSyncState(RoomSyncPhase.Ready, RoomSyncPhase.Ready),
            members = listOf(RoomMember(10), RoomMember(20, online = false)),
        )
        assertFalse(ready.canRetrySync)
        val missing = ready.copy(members = ready.members + RoomMember(30))
        assertTrue(missing.canRetrySync)
        assertFalse(missing.copy(connection = RoomConnectionState.Disconnected).canRetrySync)
        assertFalse(ready.copy(members = listOf(RoomMember(30, roleId = 3084))).canRetrySync)
    }

    /** Record all attempted reads and the latest status under the virtual clock. */
    private class Peer(scope: CoroutineScope) {
        val sent = mutableListOf<String>()
        var state = RoomSyncState()
        val subscription = RoomSubscription(
            scope = scope,
            lock = Any(),
            nextAckId = { sent.size },
            send = { name, _ -> sent.add(name) },
            onChange = { state = it },
        )
    }
}
