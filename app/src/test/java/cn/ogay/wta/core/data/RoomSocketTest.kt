package cn.ogay.wta.core.data

import cn.ogay.wta.core.model.RoomSnapshot
import cn.ogay.wta.core.model.RoomSyncPhase
import cn.ogay.wta.core.model.RoomSyncState
import cn.ogay.wta.core.network.ApiError
import cn.ogay.wta.core.network.ApiErrorKind
import cn.ogay.wta.core.network.ApiResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class RoomSocketTest {
    private lateinit var server: MockWebServer
    private lateinit var client: OkHttpClient
    private lateinit var scope: CoroutineScope

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        client = OkHttpClient.Builder()
            .connectTimeout(2, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .build()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }

    @After
    fun tearDown() {
        scope.cancel()
        client.dispatcher.executorService.shutdown()
        server.shutdown()
    }

    @Test
    fun handshakeSubscribesRoomAndForwardsEvents() {
        val listener = RecordingListener()
        val frames = CopyOnWriteArrayList<String>()
        server.enqueue(
            MockResponse().withWebSocketUpgrade(
                object : TestServerListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        webSocket.send("0{\"sid\":\"abc\"}")
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        frames += text
                        when {
                            text == "40" -> webSocket.send("40")
                            text.contains("\"rm\"") -> webSocket.send(
                                "430[{\"c\":0,\"d\":{\"r\":\"12345\",\"p\":1," +
                                    "\"m\":[{\"u\":10,\"n\":\"甲\",\"o\":1,\"l\":1}]}}]",
                            )

                            text.contains("\"rd\"") -> {
                                webSocket.send("42[\"rj\",{\"a\":20,\"n\":\"乙\",\"b\":1401,\"c\":101}]")
                                webSocket.send("42[\"ru\",{\"u\":20,\"e\":200}]")
                                webSocket.send("42[\"rc\",{\"a\":\"20|21\"}]")
                            }
                        }
                    }
                },
            ),
        )
        val socket = socket(listener, rm = "12345", subscribe = true)
        socket.connect()

        awaitEvent<ConnectedSignal>(listener)
        val snapshot = awaitEvent<RoomSnapshot>(listener)
        assertEquals("12345", snapshot.roomNo)
        assertEquals(true, snapshot.isPublic)
        assertTrue(snapshot.members.single().isOwner)
        assertEquals(20, (awaitEvent<RoomProtocolEvent.MemberJoined>(listener)).member.uid)
        assertEquals(200, (awaitEvent<RoomProtocolEvent.MemberEmote>(listener)).emoteId)
        assertEquals(listOf(20, 21), (awaitEvent<RoomProtocolEvent.MembersTapped>(listener)).uids)

        assertTrue(frames.contains("40"))
        assertTrue(frames.contains("420[\"rm\",{\"r\":\"12345\"}]"))
        assertTrue(frames.contains("421[\"rd\",{\"r\":\"12345\"}]"))
        val handshake = server.takeRequest()
        assertTrue(handshake.path!!.startsWith("/socket.io/?token=tok&rm=12345"))
        assertTrue(handshake.path!!.contains("EIO=3"))
        assertTrue(handshake.path!!.contains("transport=websocket"))
        socket.close()
    }

    @Test
    fun desktopAckAppliesMemberAppearance() {
        val listener = RecordingListener()
        server.enqueue(
            MockResponse().withWebSocketUpgrade(
                object : TestServerListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        webSocket.send("0{}")
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        when {
                            text == "40" -> webSocket.send("40")
                            text.contains("\"rm\"") -> {
                                val id = text.removePrefix("42").substringBefore('[')
                                webSocket.send(
                                    "43$id[{\"c\":0,\"d\":{\"r\":\"12345\",\"p\":0," +
                                        "\"m\":[{\"u\":20,\"n\":\"乙\",\"o\":0,\"l\":1}]}}]",
                                )
                            }

                            text.contains("\"rd\"") -> {
                                val id = text.removePrefix("42").substringBefore('[')
                                webSocket.send(
                                    "43$id[{\"c\":0,\"l\":[{\"a\":20,\"n\":\"乙\",\"b\":3084,\"c\":1610,\"d\":\"\"}]}]",
                                )
                            }
                        }
                    }
                },
            ),
        )
        val socket = socket(listener)
        socket.connect()

        awaitEvent<ConnectedSignal>(listener)
        val snapshot = awaitEvent<RoomSnapshot>(listener)
        assertEquals(20, snapshot.members.single().uid)
        val states = awaitEvent<RoomProtocolEvent.MemberStates>(listener)
        val patch = states.patches.single()
        assertEquals(20, patch.uid)
        assertEquals(3084, patch.roleId)
        assertEquals(1610, patch.accessoryId)
        socket.close()
    }

    /** A lost desktop reply must not trigger a second member query or a disconnect. */
    @Test
    fun missingDesktopAckRetriesOnlyDesktopAndAppliesTopLevelRows() = withRoomPeer {
        reply(roster, ROSTER_ACK)
        assertEquals(20, awaitEvent<RoomSnapshot>(listener).members.single().uid)
        clock.advanceTimeBy(6_000L)
        val retry = nextRequest("rd")
        assertTrue(retry.ackId != desktop.ackId)
        reply(retry, DESKTOP_ACK)
        val states = awaitEvent<RoomProtocolEvent.MemberStates>(listener)
        assertEquals(3084, states.patches.single().roleId)
        assertEquals(1, server.requestCount)
    }

    /** A rate-limited member request must not discard the desktop rows. */
    @Test
    fun limitedRosterAckRetriesOnlyRosterWithoutReconnecting() = withRoomPeer {
        reply(roster, """{"c":10007,"message":"Access forbidden","request_id":"limited"}""")
        reply(desktop, DESKTOP_ACK)
        assertEquals(20, awaitEvent<RoomProtocolEvent.MemberStates>(listener).patches.single().uid)
        clock.advanceTimeBy(6_000L)
        val retry = nextRequest("rm")
        assertTrue(retry.ackId != roster.ackId)
        reply(retry, ROSTER_ACK)
        assertEquals("12345", awaitEvent<RoomSnapshot>(listener).roomNo)
        assertEquals(1, server.requestCount)
    }

    /** Late data from an expired attempt must not overwrite a subsequent manual refresh. */
    @Test
    fun manualDesktopRefreshAfterRetryLimitIgnoresLateAcks() = withRoomPeer {
        reply(roster, ROSTER_ACK)
        awaitEvent<RoomSnapshot>(listener)
        clock.advanceTimeBy(60_000L)
        nextRequest("rd")
        nextRequest("rd")
        assertEquals(RoomSyncPhase.Ready, listener.sync.roster)
        assertEquals(RoomSyncPhase.Failed, listener.sync.desktop)
        connection.retryRoomSync()
        connection.retryRoomSync()
        val manual = nextRequest("rd")
        reply(desktop, """{"c":0,"l":[{"a":20,"b":1111}]}""")
        reply(manual, DESKTOP_ACK)
        val states = awaitEvent<RoomProtocolEvent.MemberStates>(listener)
        assertEquals(3084, states.patches.single().roleId)
        assertNoFurtherReads()
        assertEquals(1, server.requestCount)
    }

    /** An unsolicited desktop snapshot resolves an empty ack without forcing a reconnect. */
    @Test
    fun desktopEventCancelsRetryAfterEmptyAck() = withRoomPeer {
        reply(roster, ROSTER_ACK)
        reply(desktop, """{"c":0,"d":null}""")
        awaitEvent<ErrorSignal>(listener)
        push("""42["rd",{"l":[{"a":20,"b":3084}]}]""")
        awaitEvent<RoomProtocolEvent.MemberStates>(listener)
        assertNoFurtherReads()
        assertEquals(RoomSyncPhase.Ready, listener.sync.desktop)
    }

    /** Terminal authentication failures cancel the sibling query's deadline too. */
    @Test
    fun authAckStopsAllReadRetries() = withRoomPeer {
        reply(desktop, """{"c":10003,"message":"Invalid session"}""")
        assertTrue(awaitEvent<ErrorSignal>(listener).error.isAuthFailure)
        assertNoFurtherReads()
    }

    /** Room removal is terminal even when a sibling subscription has not replied. */
    @Test
    fun roomGoneStopsPendingRequestsAndManualRetry() = withRoomPeer {
        reply(roster, """{"c":80007,"message":"Room not found"}""")
        assertEquals(80007, awaitEvent<RoomGoneSignal>(listener).error.code)
        connection.retryRoomSync()
        assertNoFurtherReads()
    }

    /** A syntactically valid snapshot from a different room must not complete the active read. */
    @Test
    fun wrongRoomCannotGrantManagementDuringResync() = withRoomPeer {
        readyForManagement()
        push("""42["rt",{"a":10}]""")
        val read = nextRequest("rm")
        reply(read, OWNER_ROSTER_ACK.replace("12345", "12346"))
        assertEquals(ApiErrorKind.PARSE, awaitEvent<ErrorSignal>(listener).error.kind)
        assertEquals(RoomSyncPhase.Pending, listener.sync.roster)
        // The parse retry starts after 750 ms; don't advance beyond that attempt's own deadline.
        clock.advanceTimeBy(1_000L)
        completeRosterRefresh()
        assertNoFurtherReads()
    }

    /** Do not apply a partial kick or confuse the outgoing scalar target with a server broadcast. */
    @Test
    fun invalidRemovalEventsTriggerOnlyOneRosterQuery() = withRoomPeer {
        readyForManagement()
        push("""42["rk",{"u":[20,0]}]""")
        push("""42["rk",{"u":20}]""")
        completeRosterRefresh()
        assertFalse(listener.events.any { it is RoomProtocolEvent.MembersKicked })
        assertNoFurtherReads()
    }

    /** Both owner commands use a numeric uid only and refresh the roster, never the desktop or `rl`. */
    @Test
    fun memberWritesAreAckedOnceAndReconcileFromRoster() = withRoomPeer {
        readyForManagement()
        for ((action, name, code) in listOf(
            Triple(RoomMemberAction.Kick, "rk", 0),
            Triple(RoomMemberAction.Transfer, "rt", 200),
        )) {
            val result = sendAndReply(action, name, """{"c":$code}""")
            assertTrue(result is ApiResult.Success)
            completeRosterRefresh()
        }
        assertNoFurtherReads()
    }

    /** A rejected write remains structured; even a rate limit cannot trigger a repeated mutation. */
    @Test
    fun refusedMemberWritePreservesServerErrorWithoutReplay() = withRoomPeer {
        readyForManagement()
        val result = sendAndReply(
            RoomMemberAction.Kick, "rk", """{"c":10007,"message":"Access forbidden","request_id":"denied"}""",
        ) as ApiResult.Failure
        assertEquals(10007, result.error.code)
        assertEquals("Access forbidden", result.error.serverMessage)
        assertEquals("denied", result.error.requestId)
        assertNoFurtherReads()
    }

    /** Neither a late owner ack nor a second click can substitute for the new authoritative roster. */
    @Test
    fun timeoutAndLateAckNeverRepeatTransferOrCompleteNewRoster() = withRoomPeer {
        readyForManagement()
        runBlocking {
            val result = async(StandardTestDispatcher(clock), start = CoroutineStart.UNDISPATCHED) {
                connection.manageMember(RoomMemberAction.Transfer, 30) { true }
            }
            val write = nextRequest("rt", """{"u":30}""")
            assertTrue(connection.manageMember(RoomMemberAction.Kick, 30) { true } is ApiResult.Failure)
            clock.advanceTimeBy(8_001L)
            assertTrue(result.isCompleted)
            assertEquals(ApiErrorKind.TIMEOUT, (result.await() as ApiResult.Failure).error.kind)
            reply(write, """{"c":0}""")
        }
        completeRosterRefresh()
        assertNoFurtherReads()
    }

    /** The current wire generation must be ready, and the final callback can still veto a stale click. */
    @Test
    fun transportRejectsUnreadyOrStaleMemberWriteBeforeSending() = withRoomPeer {
        runBlocking {
            assertTrue(connection.manageMember(RoomMemberAction.Kick, 30) { true } is ApiResult.Failure)
            readyForManagement()
            assertTrue(connection.manageMember(RoomMemberAction.Kick, 30) { false } is ApiResult.Failure)
            assertTrue(connection.manageMember(RoomMemberAction.Transfer, 0) { true } is ApiResult.Failure)
        }
        assertNoFurtherReads()
    }

    /** Broken acknowledgements are unknown, not success, and trigger only a read. */
    @Test
    fun malformedMemberAckRefreshesOnlyRoster() = withRoomPeer {
        readyForManagement()
        for (body in listOf("{}", """{"c":"invalid"}""", """{"code":0}""", """{"c":null,"code":0}""")) {
            val result = sendAndReply(RoomMemberAction.Kick, "rk", body) as ApiResult.Failure
            assertEquals(ApiErrorKind.PARSE, result.error.kind)
            completeRosterRefresh()
        }
        assertNoFurtherReads()
    }

    /** A room-gone command ack follows the same terminal path as a room-gone subscription. */
    @Test
    fun missingRoomDuringMemberWriteStopsAllReads() = withRoomPeer {
        readyForManagement()
        val result = sendAndReply(RoomMemberAction.Transfer, "rt", """{"c":80007}""") as ApiResult.Failure
        assertEquals(80007, result.error.code)
        assertEquals(80007, awaitEvent<RoomGoneSignal>(listener).error.code)
        assertNoFurtherReads()
    }

    /** Click reports have one numeric gross total, their own ACK and no roster side effects. */
    @Test
    fun clickReportRequiresMatchingSocketAckWithoutRosterRecovery() = withRoomPeer {
        readyForManagement()
        runBlocking {
            for (code in listOf(0, 200)) {
                val result = async(start = CoroutineStart.UNDISPATCHED) { connection.reportClicks(12345) { true } }
                reply(nextRequest("cr", """{"num":12345}"""), """{"c":$code}""")
                assertTrue(result.await() is ApiResult.Success)
            }
            assertTrue(connection.reportClicks(0) { true } is ApiResult.Failure)
            assertTrue(connection.reportClicks(1) { false } is ApiResult.Failure)
            assertTrue(connection.reportClicks(Long.MAX_VALUE) { true } is ApiResult.Failure)
        }
        assertNoFurtherReads()
    }

    /** Preserve structured errors and never turn a lost report into a second write. */
    @Test
    fun lostOrRefusedReportsDoNotRetryOrRefreshRooms() = withRoomPeer {
        readyForManagement()
        runBlocking {
            val pending = async(start = CoroutineStart.UNDISPATCHED) {
                connection.reportClicks(42, timeoutMs = 100L) { true }
            }
            val original = nextRequest("cr", """{"num":42}""")
            push("43999[{\"c\":0}]")
            val failure = withTimeout(1_000L) { pending.await() } as ApiResult.Failure
            assertEquals(ApiErrorKind.TIMEOUT, failure.error.kind)
            reply(original, """{"c":0}""")
            reply(original, """{"c":80007}""")
            val limited = async(start = CoroutineStart.UNDISPATCHED) { connection.reportClicks(43) { true } }
            reply(nextRequest("cr", """{"num":43}"""), """{"c":10007,"message":"limited","request_id":"trace"}""")
            val error = (limited.await() as ApiResult.Failure).error
            assertEquals(10007, error.code)
            assertEquals("limited", error.serverMessage)
            assertEquals("trace", error.requestId)
            val malformed = async(start = CoroutineStart.UNDISPATCHED) { connection.reportClicks(44) { true } }
            reply(nextRequest("cr", """{"num":44}"""), """{"code":0}""")
            assertEquals(ApiErrorKind.PARSE, (malformed.await() as ApiResult.Failure).error.kind)
        }
        assertNoFurtherReads()
    }

    /** An explicit leave must never cause a later read or an automatic repeat of the leave. */
    @Test
    fun leavingBeforeSnapshotsStopsPendingReads() = withRoomPeer {
        runBlocking {
            val result = async(start = CoroutineStart.UNDISPATCHED) { connection.leaveRoom() }
            val leave = nextRequest("rl")
            clock.advanceTimeBy(60_000L)
            reply(leave, """{"c":0}""")
            assertTrue(result.await() is ApiResult.Success)
        }
        assertNoFurtherReads()
    }

    @Test
    fun forcedDisconnect90002NotifiesAuthFailureWithoutReconnect() {
        val listener = RecordingListener()
        server.enqueue(
            MockResponse().withWebSocketUpgrade(
                object : TestServerListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        webSocket.send("0{}")
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        when {
                            text == "40" -> webSocket.send("40")
                            text.contains("\"rm\"") -> webSocket.send("42[\"fd\",{\"c\":90002}]")
                        }
                    }
                },
            ),
        )
        val socket = socket(listener)
        socket.connect()

        awaitEvent<ConnectedSignal>(listener)
        awaitEvent<AuthSignal>(listener)
        val disconnected = awaitEvent<DisconnectedSignal>(listener)
        assertFalse(disconnected.willRetry)
        assertFalse(socket.isConnected)
        Thread.sleep(150)
        assertEquals(1, server.requestCount)
        socket.close()
    }

    @Test
    fun missingRoomOnDesktopAckIsReportedAsRoomGone() {
        val listener = RecordingListener()
        server.enqueue(
            MockResponse().withWebSocketUpgrade(
                object : TestServerListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        webSocket.send("0{}")
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        when {
                            text == "40" -> webSocket.send("40")
                            text.contains("\"rm\"") -> {
                                val id = text.removePrefix("42").substringBefore('[')
                                webSocket.send("43$id[{\"c\":0,\"d\":null}]")
                            }

                            text.contains("\"rd\"") -> {
                                val id = text.removePrefix("42").substringBefore('[')
                                webSocket.send("43$id[{\"c\":80007,\"message\":\"Room not found\"}]")
                            }
                        }
                    }
                },
            ),
        )
        val socket = socket(listener)
        socket.connect()

        awaitEvent<ConnectedSignal>(listener)
        awaitEvent<ErrorSignal>(listener)
        val gone = awaitEvent<RoomGoneSignal>(listener)
        assertEquals(80007, gone.error.code)
        socket.close()
    }

    @Test
    fun leaveRoomWaitsForTheAckOnTheTransientSocket() {
        val listener = RecordingListener()
        val frames = CopyOnWriteArrayList<String>()
        server.enqueue(
            MockResponse().withWebSocketUpgrade(
                object : TestServerListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        webSocket.send("0{}")
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        frames += text
                        when {
                            text == "40" -> webSocket.send("40")
                            text.contains("\"rl\"") -> {
                                val id = text.removePrefix("42").substringBefore('[')
                                webSocket.send("43$id[{\"c\":0,\"d\":null}]")
                            }
                        }
                    }
                },
            ),
        )
        val socket = socket(listener, subscribe = false)

        val result = runBlocking {
            assertTrue(socket.connectAndAwait(5_000))
            socket.leaveRoom(2_000)
        }

        assertTrue(result is ApiResult.Success)
        assertTrue(frames.any { it.matches(Regex("""42\d+\["rl",\{"r":"12345"\}\]""")) })
        socket.close()
    }

    @Test
    fun closesAndReconnectsWithTheConfiguredDelay() {
        val listener = RecordingListener()
        val connections = AtomicInteger(0)
        fun serverListener(dropAfterSubscribe: Boolean) = object : TestServerListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                connections.incrementAndGet()
                webSocket.send("0{}")
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                when {
                    text == "40" -> webSocket.send("40")
                    dropAfterSubscribe && text.contains("\"rm\"") -> webSocket.close(1000, "drop")
                }
            }
        }
        server.enqueue(MockResponse().withWebSocketUpgrade(serverListener(dropAfterSubscribe = true)))
        server.enqueue(MockResponse().withWebSocketUpgrade(serverListener(dropAfterSubscribe = false)))
        val socket = socket(
            listener,
            reconnectPolicy = ReconnectPolicy(listOf(40L)),
        )

        runBlocking {
            socket.connect()
            withTimeout(5_000) {
                while (listener.connected.get() < 2) delay(10)
            }
        }

        assertTrue(listener.connected.get() >= 2)
        assertTrue(connections.get() >= 2)
        socket.close()
    }

    /** Runs a local WebSocket with virtual heartbeat and retry timers. */
    private fun withRoomPeer(test: RoomPeer.() -> Unit) {
        val peer = RoomPeer()
        server.enqueue(MockResponse().withWebSocketUpgrade(peer))
        try {
            peer.connect()
            peer.test()
        } finally {
            peer.connection.close()
        }
    }

    /** Scripted Socket.IO peer; the test decides which subscription replies to withhold. */
    private inner class RoomPeer : TestServerListener() {
        val clock = TestCoroutineScheduler()
        val listener = RecordingListener()
        val connection = socket(
            listener,
            timerScope = CoroutineScope(scope.coroutineContext + StandardTestDispatcher(clock)),
        )
        private val requests = LinkedBlockingQueue<SocketFrame.Event>()
        private val pong = LinkedBlockingQueue<Boolean>()
        private lateinit var transport: WebSocket
        lateinit var roster: SocketFrame.Event
        lateinit var desktop: SocketFrame.Event

        /** Finish the Engine.IO handshake and capture the two independent subscriptions. */
        fun connect() {
            connection.connect()
            awaitEvent<ConnectedSignal>(listener)
            roster = nextRequest("rm")
            desktop = nextRequest("rd")
        }

        /** Start Engine.IO before acknowledging the Socket.IO namespace. */
        override fun onOpen(webSocket: WebSocket, response: Response) {
            transport = webSocket
            webSocket.send("0{}")
        }

        /** Capture writes in wire order without blocking OkHttp's reader thread. */
        override fun onMessage(webSocket: WebSocket, text: String) {
            when (val frame = RoomProtocol.parseFrame(text)) {
                SocketFrame.Connected -> webSocket.send("40")
                is SocketFrame.Event -> requests.offer(frame)
                SocketFrame.Pong -> pong.offer(true)
                else -> Unit
            }
        }

        /** Make sure both initial snapshots have actually been applied before starting a write. */
        fun readyForManagement() {
            reply(roster, OWNER_ROSTER_ACK)
            reply(desktop, DESKTOP_ACK)
            awaitFrameBarrier()
            assertEquals(RoomSyncPhase.Ready, listener.sync.roster)
            assertEquals(RoomSyncPhase.Ready, listener.sync.desktop)
        }

        /** Validate the exact one-member payload and reply to the id emitted by the client. */
        fun sendAndReply(action: RoomMemberAction, name: String, body: String): ApiResult<Unit> = runBlocking {
            val result = async(start = CoroutineStart.UNDISPATCHED) { connection.manageMember(action, 30) { true } }
            reply(nextRequest(name, """{"u":30}"""), body)
            withTimeout(2_000L) { result.await() }
        }

        /** Test the roster barrier explicitly rather than assuming a successful write updated local rows. */
        fun completeRosterRefresh() {
            val read = nextRequest("rm")
            awaitFrameBarrier()
            assertEquals(RoomSyncPhase.Pending, listener.sync.roster)
            assertEquals(RoomSyncPhase.Ready, listener.sync.desktop)
            reply(read, OWNER_ROSTER_ACK)
            awaitFrameBarrier()
            assertEquals(RoomSyncPhase.Ready, listener.sync.roster)
        }

        /** Check both the event and the complete argument before accepting a request. */
        fun nextRequest(name: String, payload: String = """{"r":"12345"}"""): SocketFrame.Event {
            val frame = requests.poll(2, TimeUnit.SECONDS) ?: throw AssertionError("No $name subscription received")
            assertEquals(name, frame.name)
            assertEquals(payload, frame.args.single().toString())
            return frame
        }

        /** Always echo the real request id, including on retried subscriptions. */
        fun reply(frame: SocketFrame.Event, body: String) {
            push("43${requireNotNull(frame.ackId)}[$body]")
        }

        /** Send a local protocol frame on the same server connection. */
        fun push(frame: String) {
            assertTrue(transport.send(frame))
        }

        /** Ping/pong fences the earlier frames and resulting writes without a wall-clock sleep. */
        private fun awaitFrameBarrier() {
            push("2")
            assertTrue("Expected pong from the original connection", pong.poll(2, TimeUnit.SECONDS) == true)
        }

        /** Verify that no query is sent before or after all remaining deadlines elapse. */
        fun assertNoFurtherReads() {
            awaitFrameBarrier()
            clock.advanceTimeBy(60_000L)
            awaitFrameBarrier()
            assertTrue("Unexpected extra request: $requests", requests.isEmpty())
        }
    }

    private companion object {
        const val OWNER_ROSTER_ACK = """{"c":0,"d":{"r":"12345","p":0,"m":[{"u":20,"o":1},{"u":30,"o":0}]}}"""
        const val ROSTER_ACK = """{"c":0,"d":{"r":"12345","p":0,"m":[{"u":20,"n":"乙","o":1,"l":1}]}}"""
        const val DESKTOP_ACK = """{"c":0,"l":[{"a":20,"n":"乙","b":3084,"c":1610,"d":""}]}"""
    }

    private fun socket(
        listener: RecordingListener,
        timerScope: CoroutineScope = scope,
        rm: String = "12345",
        subscribe: Boolean = true,
        reconnectPolicy: ReconnectPolicy = ReconnectPolicy(),
    ): RoomSocket = RoomSocket(
        webSocketFactory = client,
        baseUrl = server.url("/").toString(),
        token = "tok",
        rm = rm,
        subscribeOnConnect = subscribe,
        listener = listener,
        scope = timerScope,
        canReconnect = { true },
        networkAvailable = { true },
        reconnectPolicy = reconnectPolicy,
    )

    private inline fun <reified T> awaitEvent(
        listener: RecordingListener,
        timeoutMs: Long = 5_000,
    ): T {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) throw AssertionError("Timed out waiting for ${T::class.java.simpleName}")
            val event = listener.events.poll(remaining, TimeUnit.MILLISECONDS)
                ?: throw AssertionError("Timed out waiting for ${T::class.java.simpleName}")
            if (event is T) return event
        }
    }

    private open class TestServerListener : WebSocketListener() {
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
        }
    }

    private class RecordingListener : RoomSocket.Listener {
        val events = LinkedBlockingQueue<Any>()
        val connected = AtomicInteger(0)

        @Volatile
        var sync = RoomSyncState()

        /** Keep the original error signal contract while capturing per-feed recovery. */
        override fun onSyncChanged(sync: RoomSyncState) {
            this.sync = sync
            super.onSyncChanged(sync)
        }

        override fun onConnected() {
            connected.incrementAndGet()
            events.offer(ConnectedSignal)
        }

        override fun onDisconnected(reason: String, willRetry: Boolean) {
            events.offer(DisconnectedSignal(reason, willRetry))
        }

        override fun onRoomSnapshot(snapshot: RoomSnapshot) {
            events.offer(snapshot)
        }

        override fun onRoomGone(error: ApiError) {
            events.offer(RoomGoneSignal(error))
        }

        override fun onRoomEvent(event: RoomProtocolEvent) {
            events.offer(event)
        }

        override fun onAuthFailure() {
            events.offer(AuthSignal)
        }

        override fun onError(error: ApiError) {
            events.offer(ErrorSignal(error))
        }
    }

    private data object ConnectedSignal

    private data class DisconnectedSignal(val reason: String, val willRetry: Boolean)

    private data class RoomGoneSignal(val error: ApiError)

    private data class ErrorSignal(val error: ApiError)

    private data object AuthSignal
}
