package cn.ogay.wta.core.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import cn.ogay.wta.core.model.RoomConnectionState
import cn.ogay.wta.core.model.RoomMember
import cn.ogay.wta.core.model.RoomSnapshot
import cn.ogay.wta.core.model.RoomSyncPhase
import cn.ogay.wta.core.model.RoomSyncState
import cn.ogay.wta.core.model.RoomUiState
import cn.ogay.wta.core.model.UserProfile
import cn.ogay.wta.core.network.ApiErrorKind
import cn.ogay.wta.core.network.ApiResult
import cn.ogay.wta.input.TouchCounting
import cn.ogay.wta.input.TouchMode
import cn.ogay.wta.input.TouchSignal
import cn.ogay.wta.input.WindowTouches
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.Request
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Owner confirmation is scoped to the live account, room and authoritative membership. */
@OptIn(ExperimentalCoroutinesApi::class)
class RoomManagementTest {
    private val owner = RoomMember(10, "甲", isOwner = true)
    private val guest = RoomMember(20, "乙", online = false)
    private val ready = RoomUiState(
        roomNo = "00123",
        selfUid = 10,
        ownerUid = 10,
        isPublic = false,
        members = listOf(owner, guest),
        connection = RoomConnectionState.Connected,
        sync = RoomSyncState(roster = RoomSyncPhase.Ready),
    )

    /** Match the PC controls for offline members but reject self and unconfirmed roles. */
    @Test
    fun onlyConfirmedOwnerCanTargetAnotherCurrentMember() {
        val target = requireNotNull(ready.managementTarget(20))
        assertEquals("00123", target.room.roomNo)
        assertEquals(10, target.room.ownerUid)
        assertEquals("乙", target.nickname)
        assertEquals(20, target.uid)
        for (uid in listOf(-1, 0, 10, 30)) assertNull(ready.managementTarget(uid))
        for (state in listOf(
            ready.copy(roomNo = null), ready.copy(roomNo = ""), ready.copy(isPublic = null),
            ready.copy(ownerUid = 0), ready.copy(selfUid = 0), ready.copy(selfUid = 20),
            ready.copy(members = listOf(guest)), ready.copy(members = listOf(owner)),
            ready.copy(members = listOf(owner, guest, guest)),
            ready.copy(connection = RoomConnectionState.Reconnecting), ready.copy(sync = RoomSyncState()),
        )) {
            assertNull(state.managementTarget(20))
        }
    }

    /** Replacing an account, room, roster or target after opening the dialog invalidates the request. */
    @Test
    fun confirmationCannotSurviveReplacementButIgnoresCosmeticChanges() {
        val target = requireNotNull(ready.managementTarget(20))
        val profile = UserProfile(id = 10, roomNo = "00123")
        assertTrue(target.room.matches(profile))
        assertFalse(target.room.matches(null))
        assertFalse(target.room.matches(profile.copy(id = 11)))
        assertFalse(target.room.matches(profile.copy(roomNo = "123")))
        assertNotEquals(target, ready.copy(roomNo = "123").managementTarget(20))
        val newer = RoomStateReducer.snapshot(ready, RoomSnapshot("00123", false, ready.members))
        assertNotEquals(target, newer.managementTarget(20))
        val left = RoomStateReducer.event(ready, RoomProtocolEvent.MemberLeft(20))
        val returned = RoomStateReducer.event(left, RoomProtocolEvent.MemberJoined(guest))
        assertNotEquals(target, returned.managementTarget(20))
        val changed = RoomStateReducer.event(ready, RoomProtocolEvent.MemberUpdated(RoomMemberPatch(20, roleId = 8)))
        assertEquals(target, changed.managementTarget(20))
    }

    /** Ambiguous flags must not promote the first marked member; late desktop data cannot re-add a target. */
    @Test
    fun authoritativeMembershipCannotBeForgedByAppearanceRows() {
        val ambiguous = RoomStateReducer.snapshot(
            ready, RoomSnapshot("00123", true, listOf(owner, guest.copy(isOwner = true))),
        )
        assertFalse(ambiguous.canSetPublic)
        assertEquals(0, ambiguous.ownerUid)
        val member = RoomStateReducer.event(ready, RoomProtocolEvent.OwnerChanged(20))
        val stale = RoomProtocolEvent.MemberStates(listOf(RoomMemberPatch(10, roleId = 8, isOwner = true)))
        assertEquals(20, RoomStateReducer.event(member, stale).ownerUid)
        val kicked = RoomStateReducer.event(ready, RoomProtocolEvent.MembersKicked(listOf(20)))
        val patch = RoomProtocolEvent.MemberStates(listOf(RoomMemberPatch(20, roleId = 8)))
        assertNull(RoomStateReducer.event(kicked, patch).managementTarget(20))
    }

    /** The new owner must read the latest public flag instead of trusting an earlier member's snapshot. */
    @Test
    fun transferToSelfRequiresFreshPublicFlag() {
        val member = RoomStateReducer.event(ready, RoomProtocolEvent.OwnerChanged(20))
        assertFalse(member.canSetPublic)
        val promoted = RoomStateReducer.event(member, RoomProtocolEvent.OwnerChanged(10))
        assertNull(promoted.isPublic)
        assertFalse(promoted.canSetPublic)
        assertTrue(promoted.canRetrySync)
        val refreshed = RoomStateReducer.snapshot(promoted, RoomSnapshot("00123", true, ready.members))
        assertTrue(refreshed.canSetPublic)
    }

    /** A member can leave after confirmation while another account write owns the shared gate. */
    @Test
    fun managerRevalidatesAfterWriteGateAndResyncsNewOwnerWithoutReplay() = runTest {
        withOwner { manager, wire, gate, _ ->
            val target = requireNotNull(manager.state.value.managementTarget(20))
            gate.exclusive {
                manager.manageMember(RoomMemberAction.Kick, target)
                runCurrent()
                assertTrue(manager.state.value.loading)
                wire.receive("""42["rl",{"a":20}]""")
            }
            runCurrent()
            assertEquals(ApiErrorKind.VALIDATION, manager.state.value.error?.kind)
            assertEquals(listOf("rm", "rd"), wire.events)
            wire.receive("""42["rj",{"a":20}]""")
            wire.receive("""42["rt",{"a":10,"o":20}]""")
            wire.receive("""42["rt",{"a":20,"o":10}]""")
            runCurrent()
            assertFalse(manager.state.value.canSetPublic)
            assertEquals(listOf("rm", "rd", "rm"), wire.events)
            wire.receive("""432[{"c":0,"d":{"r":"00123","p":1,"m":[{"u":10,"o":1},{"u":20,"o":0}]}}]""")
            val current = requireNotNull(manager.state.value.managementTarget(20))
            manager.manageMember(RoomMemberAction.Transfer, current)
            runCurrent()
            assertEquals(listOf("rm", "rd", "rm", "rt"), wire.events)
            wire.receive("""433[{"c":0}]""")
            runCurrent()
            assertEquals(listOf("rm", "rd", "rm", "rt", "rm"), wire.events)
            assertFalse(manager.state.value.canSetPublic)
            assertFalse(manager.state.value.loading)
        }
    }

    /** A lost leave ack is not evidence that the server did not process the original command. */
    @Test
    fun leaveTimeoutUsesReadOnlyRecoveryWithoutOpeningAnotherSocket() = runTest {
        withOwner { manager, wire, _, _ ->
            manager.leaveRoom()
            runCurrent()
            assertEquals(listOf("rm", "rd", "rl"), wire.events)
            advanceTimeBy(RoomSocket.LEAVE_ACK_TIMEOUT_MS + 1)
            assertEquals(1, wire.connections)
            assertEquals(listOf("rm", "rd", "rl", "rm"), wire.events)
            assertEquals(ApiErrorKind.TIMEOUT, manager.state.value.error?.kind)
            assertFalse(manager.state.value.canSetPublic)
            wire.receive("""432[{"c":0}]""")
            runCurrent()
            assertEquals("00123", manager.state.value.roomNo)
            assertEquals(1, wire.events.count { it == "rl" })
        }
    }

    /** A leave queued for an old account must not be sent to a replacement session. */
    @Test
    fun signOutWhileLeaveWaitsForWriteGateSendsNothing() = runTest {
        withOwner { manager, wire, gate, session ->
            gate.exclusive {
                manager.leaveRoom()
                runCurrent()
                assertTrue(manager.state.value.loading)
                session.logout()
                runCurrent()
            }
            runCurrent()
            assertEquals(listOf("rm", "rd"), wire.events)
        }
    }

    /** A confirmed leave clears member placements and closes the room without a second command. */
    @Test
    fun leaveAckClearsRoomAndPositionsExactlyOnce() = runTest {
        withOwner { manager, wire, _, session ->
            manager.leaveRoom()
            runCurrent()
            wire.receive("""432[{"c":0}]""")
            runCurrent()
            assertNull(manager.state.value.roomNo)
            assertEquals("", session.profile.value?.roomNo)
            assertEquals(1, wire.exits)
            assertEquals(listOf("rm", "rd", "rl"), wire.events)
        }
    }

    /** A rejected management command must take the existing invalid-session path without retrying. */
    @Test
    fun authAckStopsManagementAndClearsTheSession() = runTest {
        withOwner { manager, wire, _, session ->
            val target = requireNotNull(manager.state.value.managementTarget(20))
            manager.manageMember(RoomMemberAction.Kick, target)
            runCurrent()
            wire.receive("""432[{"c":90002,"message":"expired"}]""")
            runCurrent()
            assertEquals(SessionState.SignedOut, session.state.value)
            assertNull(manager.state.value.roomNo)
            assertEquals(listOf("rm", "rd", "rk"), wire.events)
        }
    }

    /** Only fresh, counted touches drive the pet, never a restored count, an ACK or a screen resume. */
    @Test
    fun countedTouchDrivesThePetWithoutOpeningARoomAction() = runTest {
        withCounter(initial = ClickTotals(100, 105)) { sync, input, wire, session, _ ->
            val owner = requireNotNull(session.clickOwner())
            val motions = mutableListOf<ClickOwner>()
            val observer = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
                sync.touches.collect { motions += it }
            }
            assertTrue(sync.state.value.countsTouchesFor(owner.uid))
            assertFalse(sync.state.value.countsTouchesFor(owner.uid + 1))
            assertTrue(motions.isEmpty())
            input.emit(TouchSignal.Down)
            runCurrent()
            assertEquals(106L, sync.state.value.totals?.gross)
            assertEquals(listOf(owner), motions)
            wire.receive("""432[{"c":0}]""")
            runCurrent()
            assertEquals(1L, sync.state.value.totals?.pending)
            assertEquals(1, motions.size)
            repeat(3) { input.emit(TouchSignal.Down) }
            runCurrent()
            assertEquals(List(4) { owner }, motions)
            assertEquals(listOf("rm", "rd", "cr"), wire.events)
            input.emit(TouchSignal.Paused)
            input.emit(TouchSignal.Down)
            runCurrent()
            assertFalse(sync.state.value.countsTouchesFor(owner.uid))
            input.emit(TouchSignal.Ready)
            runCurrent()
            assertEquals(4, motions.size)
            observer.cancelAndJoin()
            input.emit(TouchSignal.Down)
            runCurrent()
            assertTrue(sync.touches.replayCache.isEmpty())
        }
    }

    /** Drive the actual gated report loop with a fake touch source and a local socket. */
    @Test
    fun reportsGrossTotalAfterThirtySecondsAndKeepsTouchesDuringAck() = runTest {
        withCounter { sync, input, wire, session, _ ->
            repeat(10) { input.emit(TouchSignal.Down) }
            val room = listOf("rm", "rd")
            advanceTimeBy(29_999)
            assertEquals(room, wire.events)
            advanceTimeBy(2)
            assertEquals(room + "cr", wire.events)
            assertEquals("""{"num":110}""", wire.lastBody)
            input.emit(TouchSignal.Down)
            advanceTimeBy(1_000)
            wire.receive("""432[{"c":0}]""")
            runCurrent()
            assertEquals(110L, session.profile.value?.totalClickCount)
            assertEquals(80L, session.profile.value?.availableClicks)
            assertEquals(111L, sync.state.value.totals?.gross)
            assertEquals(1L, sync.state.value.totals?.pending)
            advanceTimeBy(29_999)
            assertEquals(1, wire.events.count { it == "cr" })
            advanceTimeBy(2)
            assertEquals("""{"num":111}""", wire.lastBody)
            wire.receive("""433[{"c":200}]""")
            advanceTimeBy(90_000)
            assertEquals(room + listOf("cr", "cr"), wire.events)
            assertEquals(1, wire.connections)
        }
    }

    /** Lobby routing must never subscribe to, create, or leave a room named after the user. */
    @Test
    fun lobbyOnlyUsesUserIdForHandshakeAndStopsOnLogout() = runTest {
        withCounter(inRoom = false) { sync, input, wire, session, _ ->
            assertEquals("10", wire.request().url.queryParameter("rm"))
            input.emit(TouchSignal.Down)
            advanceTimeBy(30_001)
            assertEquals(listOf("cr"), wire.events)
            assertEquals("""{"num":101}""", wire.lastBody)
            session.logout()
            runCurrent()
            wire.receive("""430[{"c":0}]""")
            input.emit(TouchSignal.Down)
            advanceTimeBy(90_000)
            assertNull(session.profile.value)
            assertNull(sync.state.value.mode)
            assertEquals(listOf("cr"), wire.events)
            assertTrue(wire.closed)
        }
    }

    /** A locked screen or cancelled grant cannot write, including after a queued gate opens. */
    @Test
    fun pausedInputAndQueuedLogoutAreNotReported() = runTest {
        withCounter { sync, input, wire, session, gate ->
            input.emit(TouchSignal.Paused)
            input.emit(TouchSignal.Down)
            advanceTimeBy(60_000)
            assertEquals(0L, sync.state.value.totals?.pending)
            input.emit(TouchSignal.Ready)
            runCurrent()
            input.emit(TouchSignal.Down)
            gate.exclusive {
                advanceTimeBy(30_001)
                session.logout()
                runCurrent()
            }
            advanceTimeBy(30_001)
            assertEquals(listOf("rm", "rd"), wire.events)
        }
    }

    /** No new taps means an uncertain absolute report must not be replayed. */
    @Test
    fun timeoutHoldsTheWatermarkAndAuthRefusalSignsOut() = runTest {
        withCounter { sync, input, wire, session, _ ->
            input.emit(TouchSignal.Down)
            advanceTimeBy(120_000)
            assertEquals(1, wire.events.count { it == "cr" })
            assertEquals(1L, sync.state.value.totals?.pending)
            // The first report timed out at 35s. Its most recent idle tick was at 95s.
            input.emit(TouchSignal.Down)
            advanceTimeBy(5_001)
            assertTrue(sync.state.value.reporting)
            assertEquals("""{"num":102}""", wire.lastBody)
            wire.receive("""432[{"c":90002,"message":"late"}]""")
            runCurrent()
            assertTrue(session.state.value is SessionState.SignedIn)
            assertTrue(sync.state.value.reporting)
            wire.receive("""433[{"c":90002,"message":"expired"}]""")
            runCurrent()
            assertEquals(SessionState.SignedOut, session.state.value)
            assertNull(sync.state.value.mode)
        }
    }

    /** No grant means no lobby; a resumed grant can flush a previously saved absolute total. */
    @Test
    fun restoredPendingTotalWaitsForTheReaderAndDoesNotNeedAnotherTouch() = runTest {
        withCounter(inRoom = false, initial = ClickTotals(100, 173)) { sync, _, wire, session, _ ->
            assertEquals(listOf("cr"), wire.events)
            assertEquals("""{"num":173}""", wire.lastBody)
            wire.receive("""430[{"c":200}]""")
            advanceTimeBy(100_000)
            assertEquals(1, wire.events.size)
            assertEquals(173L, session.profile.value?.totalClickCount)
            assertEquals(0L, sync.state.value.totals?.pending)
        }
    }

    /** A rejected report must not disconnect an authorized reader, even in the personal lobby. */
    @Test
    fun refusedReportKeepsTheReaderAndSixPendingTouches() = runTest {
        for (inRoom in listOf(false, true)) {
            withCounter(inRoom) { sync, input, wire, session, _ ->
                val owner = requireNotNull(session.clickOwner())
                repeat(6) { input.emit(TouchSignal.Down) }
                advanceTimeBy(30_001)
                assertEquals("""{"num":106}""", wire.lastBody)
                val id = if (inRoom) 2 else 0
                wire.receive("43$id" + """[{"c":80013}]""")
                runCurrent()
                val rejected = sync.state.value
                assertEquals(6L, rejected.totals?.pending)
                assertTrue(rejected.issue.orEmpty().contains("80013"))
                assertTrue("Reader after cr: $rejected", rejected.countsTouchesFor(owner.uid))
                assertFalse(rejected.reporting)
                assertEquals(100L, session.profile.value?.totalClickCount)
                advanceTimeBy(90_000)
                assertEquals(1, wire.events.count { it == "cr" })
                input.emit(TouchSignal.Down)
                runCurrent()
                assertEquals(7L, sync.state.value.totals?.pending)
                advanceTimeBy(30_001)
                assertEquals(2, wire.events.count { it == "cr" })
                assertEquals("""{"num":107}""", wire.lastBody)
                wire.receive("43${id + 1}" + """[{"c":0}]""")
                runCurrent()
                assertNull(sync.state.value.issue)
                assertEquals(0L, sync.state.value.totals?.pending)
                assertEquals(107L, session.profile.value?.totalClickCount)
            }
        }
    }

    /** A brief lock must neither reset the 30-second window nor tear down a healthy personal lobby. */
    @Test
    fun rootLockKeepsSyncCadenceAndRefusalDoesNotRevokeInput() = runTest {
        withOwner(inRoom = false) { manager, wire, gate, session ->
            val owner = requireNotNull(session.clickOwner())
            val sync = ClickSync(session, memoryClickStore(), gate, manager::clickLinks)
            val input = MutableSharedFlow<TouchSignal>()
            val counter = TouchCounting(session, sync, this) { _, _ -> input }
            counter.enable(owner, TouchMode.ROOT)
            runCurrent()
            try {
                input.emit(TouchSignal.Ready)
                runCurrent()
                wire.receive("40")
                runCurrent()
                repeat(6) { input.emit(TouchSignal.Down) }
                advanceTimeBy(2_000)
                input.emit(TouchSignal.Paused)
                input.emit(TouchSignal.Down)
                advanceTimeBy(1_000)
                assertEquals(6L, sync.state.value.totals?.pending)
                input.emit(TouchSignal.Ready)
                runCurrent()
                if (wire.connections > 1) wire.receive("40")
                runCurrent()
                val early = wire.events.count { it == "cr" }
                if (early == 0) {
                    advanceTimeBy(26_999)
                    assertTrue(wire.events.isEmpty())
                    advanceTimeBy(2)
                }
                assertEquals("""{"num":106}""", wire.lastBody)
                wire.receive("""430[{"c":80013}]""")
                runCurrent()
                val after = sync.state.value
                val trace = "connections=${wire.connections}, earlyReports=$early, status=$after"
                assertTrue(trace, early == 0 && wire.connections == 1 && after.countsTouchesFor(owner.uid))
                assertTrue(after.issue.orEmpty().contains("80013"))
                assertEquals(TouchMode.ROOT, session.touchMode(owner))
                assertEquals(6L, after.totals?.pending)
                repeat(3) {
                    input.emit(TouchSignal.Paused)
                    advanceTimeBy(500)
                    input.emit(TouchSignal.Ready)
                    runCurrent()
                    assertTrue(sync.state.value.countsTouchesFor(owner.uid))
                }
                assertEquals(1, wire.connections)
                assertEquals(listOf("cr"), wire.events)
                input.emit(TouchSignal.Down)
                advanceTimeBy(30_000)
                assertEquals("""{"num":107}""", wire.lastBody)
                wire.receive("""431[{"c":0}]""")
                runCurrent()
                assertNull(sync.state.value.issue)
                assertEquals(0L, sync.state.value.totals?.pending)
            } finally {
                counter.stop()
                runCurrent()
            }
        }
    }

    /** A longer lock can release the idle lobby; the first new grant must not flush on its handshake. */
    @Test
    fun longLockWaitsForNewReportingWindowAndKeepsTheReader() = runTest {
        withCounter(inRoom = false) { sync, input, wire, session, _ ->
            input.emit(TouchSignal.Down)
            input.emit(TouchSignal.Paused)
            runCurrent()
            advanceTimeBy(120_000)
            assertTrue(wire.closed)
            assertEquals(1, wire.connections)
            assertTrue(wire.events.isEmpty())
            assertEquals(TouchSignal.Paused, sync.state.value.phase)
            input.emit(TouchSignal.Ready)
            runCurrent()
            assertEquals(2, wire.connections)
            wire.receive("40")
            advanceTimeBy(29_999)
            assertTrue("Unexpected report immediately after unlock: ${wire.events}", wire.events.isEmpty())
            advanceTimeBy(2)
            assertEquals("""{"num":101}""", wire.lastBody)
            wire.receive("""430[{"c":80013}]""")
            runCurrent()
            assertTrue(sync.state.value.countsTouchesFor(session.profile.value?.id))
            input.emit(TouchSignal.Paused)
            advanceTimeBy(120_000)
            input.emit(TouchSignal.Ready)
            runCurrent()
            wire.receive("40")
            advanceTimeBy(90_000)
            assertEquals(listOf("cr"), wire.events)
            assertEquals(1L, sync.state.value.totals?.pending)
        }
    }

    /** The reply to an already sent total can settle on lock, without reporting or counting locked input. */
    @Test
    fun lockAcceptsOnlyThePendingAckAndDoesNotResetBackoff() = runTest {
        withCounter(initial = ClickTotals(100, 106)) { sync, input, wire, session, _ ->
            input.emit(TouchSignal.Paused)
            runCurrent()
            wire.receive("""432[{"c":0}]""")
            input.emit(TouchSignal.Down)
            runCurrent()
            assertEquals(106L, session.profile.value?.totalClickCount)
            assertEquals(0L, sync.state.value.totals?.pending)
            input.emit(TouchSignal.Ready)
            input.emit(TouchSignal.Down)
            advanceTimeBy(30_001)
            wire.receive("""433[{"c":10007}]""")
            runCurrent()
            repeat(5) {
                input.emit(TouchSignal.Paused)
                advanceTimeBy(1_000)
                input.emit(TouchSignal.Ready)
                runCurrent()
            }
            advanceTimeBy(54_999)
            assertEquals(2, wire.events.count { it == "cr" })
            advanceTimeBy(2)
            assertEquals(3, wire.events.count { it == "cr" })
            assertEquals("""{"num":107}""", wire.lastBody)
        }
    }

    /** A matching later account snapshot may settle a refused report; no lock can replay the old total. */
    @Test
    fun updatedAccountSettlesAnUnconfirmedReportWithoutAnotherSend() = runTest {
        withCounter(initial = ClickTotals(100, 106)) { sync, _, wire, session, _ ->
            wire.receive("""432[{"c":80013}]""")
            runCurrent()
            assertTrue(sync.state.value.issue.orEmpty().contains("80013"))
            val profile = requireNotNull(session.profile.value)
            session.replaceProfileAfterWrite(profile.copy(totalClickCount = 106))
            runCurrent()
            assertEquals(0L, sync.state.value.totals?.pending)
            assertNull(sync.state.value.issue)
            advanceTimeBy(60_000)
            assertEquals(1, wire.events.count { it == "cr" })
            assertTrue(sync.state.value.countsTouchesFor(profile.id))
        }
    }

    /** A definite rate-limit refusal may retry, but never in a burst or forever. */
    @Test
    fun limitedClickReportBacksOffThenPausesOnlyReporting() = runTest {
        withCounter { sync, input, wire, _, _ ->
            input.emit(TouchSignal.Down)
            for ((i, wait) in listOf(30_000L, 60_000L, 120_000L).withIndex()) {
                advanceTimeBy(wait)
                assertEquals(i, wire.events.count { it == "cr" })
                runCurrent()
                assertEquals(i + 1, wire.events.count { it == "cr" })
                wire.receive("43${i + 2}" + """[{"c":10007,"message":"limited","request_id":"test-id"}]""")
                runCurrent()
            }
            advanceTimeBy(240_000L)
            assertEquals(3, wire.events.count { it == "cr" })
            assertTrue(sync.state.value.syncPaused)
            assertTrue(sync.state.value.countsTouchesFor(10L))
            assertEquals(1L, sync.state.value.totals?.pending)
            input.emit(TouchSignal.Paused)
            input.emit(TouchSignal.Ready)
            input.emit(TouchSignal.Down)
            advanceTimeBy(240_000L)
            assertEquals(2L, sync.state.value.totals?.pending)
            assertEquals(3, wire.events.count { it == "cr" })
            val issue = sync.state.value.issue.orEmpty()
            assertTrue(issue.contains("limited") && issue.contains("10007") && issue.contains("test-id"))
        }
    }

    /** The lobby ending a session is not evidence that the local device lost permission. */
    @Test
    fun terminalLobbyClosureDoesNotStopTheReaderOrSilentlyReconnect() = runTest {
        withCounter(inRoom = false) { sync, input, wire, session, _ ->
            wire.receive("""42["fd",{"c":90001}]""")
            runCurrent()
            assertTrue(sync.state.value.syncPaused)
            assertFalse(sync.state.value.online)
            repeat(3) { input.emit(TouchSignal.Down) }
            advanceTimeBy(90_000)
            assertTrue(sync.state.value.countsTouchesFor(session.profile.value?.id))
            assertEquals(3L, sync.state.value.totals?.pending)
            assertEquals(1, wire.connections)
            assertTrue(wire.events.isEmpty())
        }
    }

    /** No synthetic receipt: a rejected snapshot survives a pause and only a new total is eligible. */
    @Test
    fun rejectedSnapshotPreservesNewContactsAndServerDetails() = runTest {
        withCounter(initial = ClickTotals(100, 106)) { sync, input, wire, session, _ ->
            input.emit(TouchSignal.Down)
            wire.receive("""432[{"c":80013,"message":"declined","request_id":"test-refusal"}]""")
            runCurrent()
            val current = sync.state.value
            assertEquals(7L, current.totals?.pending)
            assertTrue(current.countsTouchesFor(session.profile.value?.id))
            val reason = current.issue.orEmpty()
            assertTrue(listOf("declined", "80013", "test-refusal").all { it in reason })
            assertTrue(current.totals?.canReport == true)
            assertEquals(1, wire.events.count { it == "cr" })
            advanceTimeBy(30_001)
            assertEquals("""{"num":107}""", wire.lastBody)
            wire.receive("""433[{"c":90002}]""")
            runCurrent()
            assertEquals(SessionState.SignedOut, session.state.value)
            assertNull(sync.state.value.mode)
        }
    }

    /** A replaced login with identical visible profile fields is still a new grant boundary. */
    @Test
    fun newLoginForSameIdCancelsTheOldGrantAndIgnoresLateAuth() = runTest {
        withCounter { sync, input, wire, session, _ ->
            val first = requireNotNull(session.clickOwner())
            input.emit(TouchSignal.Down)
            assertTrue(session.signInWithToken("replacement-session") is ApiResult.Success)
            runCurrent()
            assertNull(sync.state.value.mode)
            session.acknowledgeClicks(first, 102)
            session.invalidateClickOwner(first)
            assertEquals(100L, session.profile.value?.totalClickCount)
            assertTrue(session.state.value is SessionState.SignedIn)
            assertEquals(listOf("rm", "rd"), wire.events)
        }
    }

    /** A closed lobby must not compete with an actual room or issue a leave on the account socket. */
    @Test
    fun enteringAndLeavingARealRoomMovesTheReportLoop() = runTest {
        withCounter(inRoom = false) { _, input, wire, session, _ ->
            input.emit(TouchSignal.Down)
            session.updateRoomNo("00123")
            runCurrent()
            assertEquals(2, wire.connections)
            assertEquals("00123", wire.request().url.queryParameter("rm"))
            wire.receive("40")
            runCurrent()
            assertEquals(listOf("rm", "rd", "cr"), wire.events)
            wire.receive("""432[{"c":0}]""")
            runCurrent()
            wire.receive("""42["rs",{}]""")
            runCurrent()
            assertEquals("10", wire.request().url.queryParameter("rm"))
            assertEquals(3, wire.connections)
            wire.receive("40")
            runCurrent()
            assertEquals(listOf("rm", "rd", "cr"), wire.events)
        }
    }

    /** No permission and no reader: the account must never get a socket or a synthetic tap. */
    @Test
    fun deniedReaderCannotOpenLobbyEvenWithStoredPendingClicks() = runTest {
        withOwner(inRoom = false) { manager, wire, gate, session ->
            val store = memoryClickStore()
            store.save(10, ClickTotals(100, 103))
            val sync = ClickSync(session, store, gate, manager::clickLinks)
            sync.run(requireNotNull(session.clickOwner()), TouchMode.ROOT, flow { throw ClickUnavailable("denied") })
            assertNull(sync.state.value.mode)
            assertEquals("denied", sync.state.value.issue)
            assertEquals(ClickTotals(100, 103), store.load(10, 100))
            assertEquals(0, wire.connections)
        }
    }

    /** Rapid contacts coalesce on disk and a user stop flushes locally without an unrequested send. */
    @Test
    fun localCheckpointAndStopDoNotFireExtraReports() = runTest {
        withOwner { manager, wire, gate, session ->
            val store = memoryClickStore()
            val sync = ClickSync(session, store, gate, manager::clickLinks)
            val input = MutableSharedFlow<TouchSignal>()
            val job = startCounting(sync, session, input, TouchMode.ROOT)
            wire.receive("""431[{"c":0,"l":[{"a":10,"b":1,"c":0}]}]""")
            repeat(15) { input.emit(TouchSignal.Down) }
            advanceTimeBy(4_999)
            assertEquals(ClickTotals(100), store.load(10, 100))
            advanceTimeBy(2)
            assertEquals(ClickTotals(100, 115), store.load(10, 100))
            input.emit(TouchSignal.Down)
            runCurrent()
            job.cancelAndJoin()
            assertEquals(ClickTotals(100, 116), store.load(10, 100))
            assertNull(sync.state.value.mode)
            assertEquals(listOf("rm", "rd"), wire.events)
        }
    }

    /** Only Ready remembers a choice; a new task reuses it without prompting or double binding. */
    @Test
    fun restartRevalidatesTheChosenReaderAndStopForgetsIt() = runTest {
        withOwner(inRoom = false) { manager, wire, gate, session ->
            val owner = requireNotNull(session.clickOwner())
            val sync = ClickSync(session, memoryClickStore(), gate, manager::clickLinks)
            val input = MutableSharedFlow<TouchSignal>()
            val binds = mutableListOf<Pair<TouchMode, Boolean>>()
            fun counter(scope: CoroutineScope) = TouchCounting(session, sync, scope) { mode, interactive ->
                binds += mode to interactive
                input
            }
            val firstTask = Job()
            val first = counter(CoroutineScope(coroutineContext + firstTask))
            first.restore()
            runCurrent()
            assertTrue(binds.isEmpty())
            first.enable(owner, TouchMode.SHIZUKU)
            runCurrent()
            assertNull(session.touchMode(owner))
            input.emit(TouchSignal.Ready)
            runCurrent()
            assertEquals(TouchMode.SHIZUKU, session.touchMode(owner))
            firstTask.cancelAndJoin()
            assertNull(sync.state.value.mode)
            val before = wire.connections
            val second = counter(this)
            second.restore()
            second.restore()
            runCurrent()
            assertEquals(listOf(TouchMode.SHIZUKU to true, TouchMode.SHIZUKU to false), binds)
            assertEquals(before, wire.connections)
            assertFalse(sync.state.value.countsTouchesFor(owner.uid))
            input.emit(TouchSignal.Ready)
            runCurrent()
            assertTrue(sync.state.value.countsTouchesFor(owner.uid))
            second.stop()
            runCurrent()
            assertNull(session.touchMode(owner))
            assertNull(sync.state.value.mode)
            counter(this).restore()
            runCurrent()
            assertEquals(2, binds.size)
        }
    }

    /** Neither an initial denial nor a stale saved manager grants access or changes providers. */
    @Test
    fun failedTouchRestorationCanBeDisabledWithoutAnActiveReader() = runTest {
        withOwner(inRoom = false) { manager, wire, gate, session ->
            val owner = requireNotNull(session.clickOwner())
            val sync = ClickSync(session, memoryClickStore(), gate, manager::clickLinks)
            val attempts = mutableListOf<Pair<TouchMode, Boolean>>()
            val counter = TouchCounting(session, sync, this) { mode, interactive ->
                attempts += mode to interactive
                flow { throw ClickUnavailable("unavailable") }
            }
            session.setTouchMode(owner, TouchMode.ROOT)
            counter.restore()
            runCurrent()
            assertEquals(TouchMode.ROOT, counter.remembered.value)
            assertNull(sync.state.value.mode)
            assertEquals("unavailable", sync.state.value.issue)
            counter.stop()
            runCurrent()
            assertNull(counter.remembered.value)
            counter.enable(owner, TouchMode.SHIZUKU)
            runCurrent()
            assertNull(session.touchMode(owner))
            assertEquals(listOf(TouchMode.ROOT to false, TouchMode.SHIZUKU to true), attempts)
            assertEquals(0, wire.connections)
        }
    }

    /** Opting out must not wait for the authorization manager, or count a late Ready in a cancelled task. */
    @Test
    fun stopDuringRestoreCancelsTheUnconfirmedReaderAndPersistsBeforeTaskRemoval() = runTest {
        withOwner(inRoom = false) { manager, wire, gate, session ->
            val owner = requireNotNull(session.clickOwner())
            val sync = ClickSync(session, memoryClickStore(), gate, manager::clickLinks)
            val input = MutableSharedFlow<TouchSignal>()
            val task = Job()
            val counter = TouchCounting(session, sync, CoroutineScope(coroutineContext + task)) { _, _ -> input }
            assertTrue(session.setTouchMode(owner, TouchMode.SHIZUKU))
            counter.restore()
            runCurrent()
            assertEquals(TouchMode.SHIZUKU, sync.state.value.mode)
            assertFalse(sync.state.value.countsTouchesFor(owner.uid))
            counter.stop()
            task.cancelAndJoin()
            input.emit(TouchSignal.Ready)
            runCurrent()
            assertNull(session.touchMode(owner))
            assertNull(sync.state.value.mode)
            assertEquals(0, wire.connections)
        }
    }

    /** A remembered reader interrupted after startup can be rechecked only on a later foreground resume. */
    @Test
    fun interruptedReaderCanResumeButDenialIsNotRetried() = runTest {
        withOwner(inRoom = false) { manager, _, gate, session ->
            val owner = requireNotNull(session.clickOwner())
            val sync = ClickSync(session, memoryClickStore(), gate, manager::clickLinks)
            val input = MutableSharedFlow<TouchSignal>()
            val attempts = mutableListOf<Pair<TouchMode, Boolean>>()
            val counter = TouchCounting(session, sync, this) { mode, interactive ->
                attempts += mode to interactive
                if (interactive) input.onEach {
                    if (it == TouchSignal.Paused) throw ClickUnavailable("disconnected", retryOnResume = true)
                } else flow { throw ClickUnavailable("denied") }
            }
            counter.enable(owner, TouchMode.ROOT)
            runCurrent()
            input.emit(TouchSignal.Ready)
            input.emit(TouchSignal.Paused)
            advanceTimeBy(180_000)
            assertNull(sync.state.value.mode)
            assertEquals("disconnected", sync.state.value.issue)
            assertEquals(1, attempts.size)
            repeat(3) { counter.restore(); runCurrent() }
            assertEquals(listOf(TouchMode.ROOT to true, TouchMode.ROOT to false), attempts)
            assertEquals("denied", sync.state.value.issue)
            counter.stop()
            runCurrent()
            assertNull(session.touchMode(owner))
        }
    }

    /** A reader lost while locked retries once automatically on the next unlock without an Activity resume. */
    @Test
    fun interruptedReaderRetriesOnceOnNextUnlockWithoutActivityResume() = runTest {
        withOwner(inRoom = false) { manager, _, gate, session ->
            val owner = requireNotNull(session.clickOwner())
            val sync = ClickSync(session, memoryClickStore(), gate, manager::clickLinks)
            val input = MutableSharedFlow<TouchSignal>()
            val unlocked = MutableStateFlow(true)
            val attempts = mutableListOf<Pair<TouchMode, Boolean>>()
            val counter = TouchCounting(session, sync, this, unlocked) { mode, interactive ->
                attempts += mode to interactive
                if (interactive) input.onEach {
                    if (it == TouchSignal.Paused) throw ClickUnavailable("disconnected", retryOnResume = true)
                } else flow { throw ClickUnavailable("denied") }
            }
            counter.enable(owner, TouchMode.ROOT)
            runCurrent()
            input.emit(TouchSignal.Ready)
            unlocked.value = false
            input.emit(TouchSignal.Paused)
            runCurrent()
            advanceTimeBy(180_000)
            assertEquals(1, attempts.size)
            assertEquals("disconnected", sync.state.value.issue)
            unlocked.value = true
            runCurrent()
            assertEquals(listOf(TouchMode.ROOT to true, TouchMode.ROOT to false), attempts)
            assertEquals("denied", sync.state.value.issue)
            unlocked.value = false
            runCurrent()
            unlocked.value = true
            runCurrent()
            assertEquals(2, attempts.size)
        }
    }

    /** Stopping counting cancels any pending unlock reconnect and forgets the saved mode. */
    @Test
    fun stopCancelsPendingUnlockRetry() = runTest {
        withOwner(inRoom = false) { manager, _, gate, session ->
            val owner = requireNotNull(session.clickOwner())
            val sync = ClickSync(session, memoryClickStore(), gate, manager::clickLinks)
            val input = MutableSharedFlow<TouchSignal>()
            val unlocked = MutableStateFlow(true)
            val attempts = mutableListOf<Pair<TouchMode, Boolean>>()
            val counter = TouchCounting(session, sync, this, unlocked) { mode, interactive ->
                attempts += mode to interactive
                input.onEach {
                    if (it == TouchSignal.Paused) throw ClickUnavailable("disconnected", retryOnResume = true)
                }
            }
            counter.enable(owner, TouchMode.SHIZUKU)
            runCurrent()
            input.emit(TouchSignal.Ready)
            unlocked.value = false
            input.emit(TouchSignal.Paused)
            runCurrent()
            counter.stop()
            runCurrent()
            unlocked.value = true
            runCurrent()
            assertEquals(listOf(TouchMode.SHIZUKU to true), attempts)
            assertNull(session.touchMode(owner))
        }
    }

    /** A real, interactive self window is required before enabling, remembering or reporting this source. */
    @Test
    fun windowModeFollowsTheVisiblePetAndNeverReplaysHiddenOrLockedContacts() = runTest {
        withOwner(inRoom = false) { manager, wire, gate, session ->
            val owner = requireNotNull(session.clickOwner())
            val sync = ClickSync(session, memoryClickStore(), gate, manager::clickLinks)
            val window = WindowTouches()
            val unlocked = MutableStateFlow(true)
            var allowed = true
            val counter = TouchCounting(session, sync, this) { mode, _ ->
                assertEquals(TouchMode.WINDOW, mode)
                window.signals(unlocked) { allowed }
            }
            val motions = mutableListOf<ClickOwner>()
            backgroundScope.launch { sync.touches.collect { motions += it } }
            counter.enable(owner, TouchMode.WINDOW)
            runCurrent()
            window.down()
            assertEquals(TouchSignal.Paused, sync.state.value.phase)
            assertNull(session.touchMode(owner))
            assertEquals(0, wire.connections)
            window.setWatching(true)
            runCurrent()
            assertEquals(TouchMode.WINDOW, session.touchMode(owner))
            assertTrue(sync.state.value.countsTouchesFor(owner.uid))
            wire.receive("40")
            runCurrent()
            repeat(2) { window.down() }
            runCurrent()
            assertEquals(listOf(owner, owner), motions)
            advanceTimeBy(30_001)
            assertEquals("""{"num":102}""", wire.lastBody)
            wire.receive("""430[{"c":0}]""")
            runCurrent()
            assertEquals(0L, sync.state.value.totals?.pending)
            allowed = false
            window.down()
            runCurrent()
            unlocked.value = false
            runCurrent()
            assertEquals(TouchSignal.Paused, sync.state.value.phase)
            window.down()
            window.setWatching(false)
            runCurrent()
            allowed = true
            unlocked.value = true
            runCurrent()
            assertEquals(TouchSignal.Paused, sync.state.value.phase)
            window.down()
            window.setWatching(true)
            runCurrent()
            window.down()
            runCurrent()
            assertEquals(3, motions.size)
            assertEquals(103L, sync.state.value.totals?.gross)
            counter.stop()
            runCurrent()
            window.down()
            runCurrent()
            assertEquals(3, motions.size)
            assertNull(session.touchMode(owner))
            assertNull(sync.state.value.mode)
        }
    }

    /** Simulate persisted counters without writing Android preferences or any real account. */
    private fun memoryClickStore() = ClickStore(object : DataStore<Preferences> {
        override val data = MutableStateFlow(emptyPreferences())
        override suspend fun updateData(transform: suspend (Preferences) -> Preferences) =
            transform(data.value).also { data.value = it }
    })

    /** Do not signal readiness before the counter subscribes to the fake input source. */
    private suspend fun TestScope.startCounting(
        sync: ClickSync, session: SessionManager, input: MutableSharedFlow<TouchSignal>, mode: TouchMode,
        beforeReady: () -> Unit = {},
    ): Job {
        val job = launch { sync.run(requireNotNull(session.clickOwner()), mode, input) }
        runCurrent()
        beforeReady()
        input.emit(TouchSignal.Ready)
        runCurrent()
        return job
    }

    /** The input source has no access to network or credentials. */
    private suspend fun TestScope.withCounter(
        inRoom: Boolean = true,
        initial: ClickTotals? = null,
        block: suspend (ClickSync, MutableSharedFlow<TouchSignal>, LocalTransport, SessionManager, WriteGate) -> Unit,
    ) {
        withOwner(inRoom) { manager, wire, gate, session ->
            val store = memoryClickStore()
            if (initial != null) store.save(10, initial)
            val sync = ClickSync(session, store, gate, manager::clickLinks)
            val input = MutableSharedFlow<TouchSignal>()
            val job = startCounting(sync, session, input, TouchMode.SHIZUKU) {
                if (!inRoom) assertEquals(0, wire.connections)
            }
            try {
                if (inRoom) wire.receive("""431[{"c":0,"l":[{"a":10,"b":1,"c":0}]}]""") else wire.receive("40")
                runCurrent()
                block(sync, input, wire, session, gate)
            } finally {
                job.cancelAndJoin()
            }
        }
    }

    /** Start a local authoritative roster under a controllable scheduler and always close its transport. */
    private suspend fun TestScope.withOwner(
        inRoom: Boolean = true,
        block: suspend (RoomManager, LocalTransport, WriteGate, SessionManager) -> Unit,
    ) {
        val account = LocalAccount(if (inRoom) "00123" else "")
        val token = SessionTokenHolder()
        val session = SessionManager(account, account, token)
        session.restore()
        val wire = LocalTransport()
        val gate = WriteGate()
        val manager = RoomManager(
            account, session, token::token, gate, wire, "https://room.example.com", StandardTestDispatcher(testScheduler),
            onRoomExited = { wire.exits++ },
        )
        try {
            manager.start()
            runCurrent()
            if (inRoom) {
                wire.receive("40")
                wire.receive("""430[{"c":0,"d":{"r":"00123","p":0,"m":[{"u":10,"o":1},{"u":20,"o":0}]}}]""")
            } else {
                assertEquals(0, wire.connections)
            }
            block(manager, wire, gate, session)
        } finally {
            manager.shutdown()
        }
    }

    /** Only a local restore is permitted; unexpected REST writes fail the test. */
    private class LocalAccount(private val room: String) : SessionStore, AuthApi, RoomApi {
        private var stored = StoredSession(token = "local", expireAtMs = Long.MAX_VALUE)
        override suspend fun read(): StoredSession = stored
        override suspend fun write(session: StoredSession) { stored = session }
        override suspend fun fetchProfile(token: String) = ApiResult.Success(
            UserProfile(id = 10, roomNo = room, totalClickCount = 100, totalClickConsume = 30),
        )
        override suspend fun renewToken(token: String) = ApiResult.Success(null)
        override suspend fun requestUidCode(playerId: Long): Nothing = error("unexpected login")
        override suspend fun loginWithUid(playerId: Long, code: Int): Nothing = error("unexpected login")
        override suspend fun createRoom(): Nothing = error("unexpected create")
        override suspend fun joinRoom(roomNo: String): Nothing = error("unexpected join")
        override suspend fun randomJoin(): Nothing = error("unexpected random join")
        override suspend fun setPublic(roomNo: String, isPublic: Boolean): Nothing = error("unexpected public write")
    }

    /** Deliver frames synchronously while the manager's coroutines run on the virtual test dispatcher. */
    private class LocalTransport : WebSocket.Factory, WebSocket {
        val events = mutableListOf<String>()
        var lastBody = ""
        var closed = false
        var exits = 0
        var connections = 0
        private lateinit var listener: WebSocketListener
        private lateinit var handshake: Request

        override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
            connections++
            handshake = request
            this.listener = listener
            return this
        }

        /** Feed just this test socket; never open an actual connection. */
        fun receive(text: String) = listener.onMessage(this, text)

        override fun send(text: String): Boolean {
            (RoomProtocol.parseFrame(text) as? SocketFrame.Event)?.let {
                events += it.name
                lastBody = it.args.firstOrNull().toString()
            }
            return true
        }

        override fun request(): Request = handshake
        override fun queueSize(): Long = 0L
        override fun send(bytes: ByteString): Boolean = false
        override fun close(code: Int, reason: String?): Boolean {
            closed = true
            return true
        }
        override fun cancel() = Unit
    }
}
