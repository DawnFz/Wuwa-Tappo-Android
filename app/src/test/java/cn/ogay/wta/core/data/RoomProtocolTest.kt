package cn.ogay.wta.core.data

import cn.ogay.wta.core.model.RoomMember
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RoomProtocolTest {
    @Test
    fun socketUrlUsesWebSocketEngineIoVersionAndRoomQuery() {
        val url = RoomProtocol.socketUrl("https://api.example.com", "tok", "12345")

        assertEquals(
            "wss://api.example.com/socket.io/?token=tok&rm=12345&EIO=3&transport=websocket",
            url,
        )
        assertEquals(
            "ws://localhost:8080/socket.io/?token=tok&rm=99&EIO=3&transport=websocket",
            RoomProtocol.socketUrl("http://localhost:8080/", "tok", "99"),
        )
    }

    @Test
    fun socketUrlOmitsBlankTokenAndRoom() {
        val url = RoomProtocol.socketUrl("https://api.example.com", null, "")
        assertEquals("wss://api.example.com/socket.io/?EIO=3&transport=websocket", url)
    }

    @Test
    fun encodesEventsWithAndWithoutAckIds() {
        assertEquals("42[\"rc\"]", RoomProtocol.encodeEvent("rc"))
        assertEquals(
            "420[\"rm\",{\"r\":\"12345\"}]",
            RoomProtocol.encodeEvent("rm", listOf(obj("""{"r":"12345"}""")), ackId = 0),
        )
        assertEquals(
            "4212[\"re\",{\"e\":200}]",
            RoomProtocol.encodeEvent("re", listOf(obj("""{"e":200}""")), ackId = 12),
        )
    }

    @Test
    fun parsesEngineAndSocketFrames() {
        assertTrue(RoomProtocol.parseFrame("0{\"sid\":\"x\"}") is SocketFrame.Open)
        assertEquals(SocketFrame.Connected, RoomProtocol.parseFrame("40"))
        assertEquals(SocketFrame.Connected, RoomProtocol.parseFrame("40/socket.io"))
        assertEquals(SocketFrame.Disconnected, RoomProtocol.parseFrame("41"))
        assertEquals(SocketFrame.Ping, RoomProtocol.parseFrame("2"))
        assertEquals(SocketFrame.Pong, RoomProtocol.parseFrame("3"))
        assertEquals(SocketFrame.Noop, RoomProtocol.parseFrame("6"))
    }

    @Test
    fun parsesEventPayloadAndOptionalAckId() {
        val plain = RoomProtocol.parseFrame("42[\"rj\",{\"a\":9,\"n\":\"甲\",\"b\":1,\"c\":2,\"d\":\"3\"}]")
        val event = plain as SocketFrame.Event
        assertEquals("rj", event.name)
        assertNull(event.ackId)
        assertEquals(9, (event.args.single() as JsonObject)["a"]?.toString()?.toInt())

        val ackEvent = RoomProtocol.parseFrame("427[\"rc\",{\"a\":9}]")
        assertEquals(7, (ackEvent as SocketFrame.Event).ackId)
    }

    @Test
    fun parsesAckEnvelopeAndErrors() {
        val frame = RoomProtocol.parseFrame("430[{\"c\":0,\"d\":{\"r\":\"12345\",\"p\":1,\"m\":[]}}]")
        val ack = frame as SocketFrame.Ack
        assertEquals(0, ack.id)
        val envelope = RoomProtocol.parseAckEnvelope(ack.args.firstOrNull())!!
        assertTrue(envelope.isSuccess)
        assertEquals("12345", RoomProtocol.roomNoOf(envelope.data))

        val failure = RoomProtocol.parseAckEnvelope(
            obj("""{"c":80007,"message":"Room not found","request_id":"rid-7"}"""),
        )!!
        assertFalse(failure.isSuccess)
        val error = failure.toError()
        assertEquals(80007, error.code)
        assertEquals("Room not found", error.serverMessage)
        assertEquals("rid-7", error.requestId)
    }

    @Test
    fun parsesRoomSnapshotWithOwnerAndOnline() {
        val snapshot = RoomProtocol.parseRoomSnapshot(
            obj(
                """
                {"r":"12345","p":1,"m":[
                  {"u":10,"n":"房主","o":1,"l":1},
                  {"u":20,"n":"成员","o":0,"l":0}
                ]}
                """.trimIndent(),
            ),
        )!!

        assertEquals("12345", snapshot.roomNo)
        assertEquals(true, snapshot.isPublic)
        assertEquals(listOf(10, 20), snapshot.members.map { it.uid })
        assertTrue(snapshot.members[0].isOwner)
        assertTrue(snapshot.members[0].online)
        assertFalse(snapshot.members[1].isOwner)
        assertFalse(snapshot.members[1].online)
    }

    /** Only the explicit public/private flags are authoritative; the inner c is not a capacity. */
    @Test
    fun absentOrMalformedPublicFlagIsNotPrivate() {
        for (field in listOf("", ",\"p\":null", ",\"p\":2", ",\"p\":true", ",\"p\":\"1\"")) {
            val snapshot = RoomProtocol.parseRoomSnapshot(obj("""{"r":"001","m":[{"u":1}],"c":6$field}"""))!!
            assertNull(snapshot.isPublic)
        }
        assertEquals(false, RoomProtocol.parseRoomSnapshot(obj("""{"r":"001","p":0,"m":[{"u":1}]}"""))?.isPublic)
    }

    /** A permissive display alias or conflicting identity must never grant administrative rights. */
    @Test
    fun requiresAuthoritativeIdentityAndNumericOwnerFlag() {
        for (field in listOf("\"o\":\"yes\"", "\"owner\":true", "\"o\":2", "\"o\":true")) {
            val snapshot = RoomProtocol.parseRoomSnapshot(obj("""{"r":"001","p":0,"m":[{"u":1,$field}]}"""))!!
            assertFalse(snapshot.members.single().isOwner)
        }
        val conflict = obj("""{"r":"001","p":0,"m":[{"u":1,"a":2,"o":1}]}""")
        assertNull(RoomProtocol.parseRoomSnapshot(conflict))
    }

    /** Missing, nonpositive and self-transfers must not turn the actor into an owner. */
    @Test
    fun ignoresAmbiguousOwnershipChanges() {
        for (payload in listOf("""{"a":4}""", """{"o":5}""", """{"a":1,"o":0}""", """{"a":1,"o":1}""")) {
            val frame = SocketFrame.Event("rt", listOf(obj(payload)), null)
            assertNull(RoomProtocol.parseProtocolEvent(frame))
        }
    }

    @Test
    fun parsesDesktopStateRowsAsMemberPatches() {
        val event = protocolEvent(
            "rd",
            """[{"a":20,"n":"乙","b":1401,"c":101,"d":"200"}]""",
        ) as RoomProtocolEvent.MemberStates

        val patch = event.patches.single()
        assertEquals(20, patch.uid)
        assertEquals("乙", patch.nickname)
        assertEquals(1401, patch.roleId)
        assertEquals(101, patch.accessoryId)
        assertNull(patch.online)
    }

    @Test
    fun parsesAppearanceRowsFromTopLevelAckList() {
        val envelope = RoomProtocol.parseAckEnvelope(
            obj(
                """{"c":0,"l":[
                    {"a":20,"n":"乙","b":3084,"c":1610,"d":""},
                    {"a":21,"n":"丙","b":338,"c":0,"d":""}
                ]}""",
            ),
        )!!
        assertTrue(envelope.isSuccess)

        val states = RoomProtocol.parseDesktopEvent(envelope.data) as RoomProtocolEvent.MemberStates
        assertEquals(2, states.patches.size)
        val first = states.patches[0]
        assertEquals(20, first.uid)
        assertEquals(3084, first.roleId)
        assertEquals(1610, first.accessoryId)
        val second = states.patches[1]
        assertEquals(21, second.uid)
        assertEquals(338, second.roleId)
        assertEquals(0, second.accessoryId)
    }

    @Test
    fun parsesWrappedDesktopRowsFromAckOrEvent() {
        val states = protocolEvent(
            "rd",
            """{"c":0,"d":{"l":[{"a":20,"n":"乙","b":15011001,"c":101}]}}""",
        ) as RoomProtocolEvent.MemberStates
        val patch = states.patches.single()
        assertEquals(20, patch.uid)
        assertEquals("乙", patch.nickname)
        assertEquals(15011001, patch.roleId)
        assertEquals(101, patch.accessoryId)
        assertNull(patch.online)

        val single = protocolEvent("rd", """{"a":20,"b":15011001,"c":101}""")
            as RoomProtocolEvent.MemberUpdated
        assertEquals(15011001, single.patch.roleId)
        assertEquals(101, single.patch.accessoryId)
    }

    @Test
    fun parsesJoinLeaveOfflineKickAndOwnerEvents() {
        val joined = protocolEvent(
            "rj",
            """{"a":20,"n":"乙","b":1401,"c":101,"d":"200"}""",
        ) as RoomProtocolEvent.MemberJoined
        assertEquals(20, joined.member.uid)
        assertEquals(1401, joined.member.roleId)
        assertEquals(101, joined.member.accessoryId)

        assertEquals(20, (protocolEvent("rl", """{"a":20}""") as RoomProtocolEvent.MemberLeft).uid)
        assertEquals(20, (protocolEvent("ro", """{"u":20}""") as RoomProtocolEvent.MemberOffline).uid)

        val kicked = protocolEvent("rk", """{"u":[20,21]}""") as RoomProtocolEvent.MembersKicked
        assertEquals(listOf(20, 21), kicked.uids)

        val owner = protocolEvent("rt", """{"a":20,"o":10}""") as RoomProtocolEvent.OwnerChanged
        // The official room handler transfers ownership to `o`, not the actor `a`.
        assertEquals(10, owner.ownerUid)
        assertEquals(RoomProtocolEvent.RoomClosed, protocolEvent("rs", "{}"))
    }

    @Test
    fun parsesTapListAndNumericOrStringEmote() {
        val taps = protocolEvent("rc", """{"a":"2|3|2"}""") as RoomProtocolEvent.MembersTapped
        assertEquals(listOf(2, 3), taps.uids)

        val update = protocolEvent("rc", """{"a":20,"n":"乙","b":1401,"c":101}""")
            as RoomProtocolEvent.MemberUpdated
        assertEquals(20, update.patch.uid)
        assertEquals(true, update.patch.online)

        val emote = protocolEvent("ru", """{"u":20,"e":"200"}""")
            as RoomProtocolEvent.MemberEmote
        assertEquals(20, emote.uid)
        assertEquals(200, emote.emoteId)

        val forced = protocolEvent("fd", """{"c":90002}""")
            as RoomProtocolEvent.ForcedDisconnect
        assertEquals(90002, forced.code)
    }

    @Test
    fun rejectsMalformedFramesAndPayloadsWithoutThrowing() {
        assertTrue(RoomProtocol.parseFrame("") is SocketFrame.Malformed)
        assertTrue(RoomProtocol.parseFrame("not-a-frame") is SocketFrame.Malformed)
        assertTrue(RoomProtocol.parseFrame("42[\"only-name\"" ) is SocketFrame.Malformed)
        assertNull(RoomProtocol.parseAckEnvelope(obj("""{"d":{}}""")))
        assertNull(RoomProtocol.parseRoomSnapshot(obj("""{"m":[]}""")))
        assertNull(RoomProtocol.parseProtocolEvent(SocketFrame.Event("rj", emptyList(), null)))
        assertNull(RoomProtocol.parseProtocolEvent(SocketFrame.Event("unknown", listOf(obj("{}")), null)))
    }

    @Test
    fun roomNoAcceptsPrimitiveAndObjectShapes() {
        assertEquals("88", RoomProtocol.roomNoOf(obj("""{"room_no":88}""")))
        assertEquals("88", RoomProtocol.roomNoOf(obj("""{"roomNo":"88"}""")))
        assertEquals("88", RoomProtocol.roomNoOf(obj("""{"r":"88"}""")))
        assertEquals("88", RoomProtocol.roomNoOf(Json.parseToJsonElement("\"88\"")))
        assertNull(RoomProtocol.roomNoOf(Json.parseToJsonElement("{}")))
    }

    private fun protocolEvent(name: String, payload: String): RoomProtocolEvent? =
        RoomProtocol.parseProtocolEvent(
            SocketFrame.Event(name = name, args = listOf(Json.parseToJsonElement(payload)), ackId = null),
        )

    private fun obj(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject
}
