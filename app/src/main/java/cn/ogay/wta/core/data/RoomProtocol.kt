package cn.ogay.wta.core.data

import cn.ogay.wta.core.model.ApiCodes
import cn.ogay.wta.core.model.RoomMember
import cn.ogay.wta.core.model.RoomSnapshot
import cn.ogay.wta.core.network.ApiError
import cn.ogay.wta.core.network.ApiErrorKind
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** A decoded Engine.IO/Socket.IO text frame. Binary packets are not used by the room protocol. */
sealed interface SocketFrame {
    data class Open(val payload: String?) : SocketFrame

    data object Connected : SocketFrame

    data object Disconnected : SocketFrame

    data object Ping : SocketFrame

    data object Pong : SocketFrame

    data object Noop : SocketFrame

    data object Upgrade : SocketFrame

    data class Event(
        val name: String,
        val args: List<JsonElement>,
        val ackId: Int?,
    ) : SocketFrame

    data class Ack(val id: Int, val args: List<JsonElement>) : SocketFrame

    data class SocketError(val payload: JsonElement?, val raw: String) : SocketFrame

    data class Malformed(val raw: String) : SocketFrame
}

/** Both owner events carry exactly one numeric target, not an array or room number. */
enum class RoomMemberAction(val event: String) { Kick("rk"), Transfer("rt") }

/** The room acknowledgement envelope `{c, d, message?, request_id?}`. */
data class RoomAckEnvelope(
    val code: Int?,
    val data: JsonElement?,
    val message: String?,
    val requestId: String?,
) {
    val isSuccess: Boolean
        get() = code != null && ApiCodes.isSuccess(code)

    fun toError(): ApiError {
        val actualCode = code
        return ApiError(
            kind = when {
                actualCode == null -> ApiErrorKind.PARSE
                ApiCodes.isAuthFailure(actualCode) -> ApiErrorKind.AUTH
                else -> ApiErrorKind.BUSINESS
            },
            code = actualCode,
            serverMessage = message,
            requestId = requestId,
            detail = if (actualCode == null) "房间响应格式无效" else null,
        )
    }
}

/** A partial member update carried by `rd`/`rc`; null fields mean "not present". */
data class RoomMemberPatch(
    val uid: Int,
    val nickname: String? = null,
    val roleId: Int? = null,
    val accessoryId: Int? = null,
    val online: Boolean? = null,
    val isOwner: Boolean? = null,
)

/** Protocol facts translated from Socket.IO events into room semantics. */
sealed interface RoomProtocolEvent {
    data class MemberJoined(val member: RoomMember) : RoomProtocolEvent

    data class MemberLeft(val uid: Int) : RoomProtocolEvent

    data class MemberOffline(val uid: Int) : RoomProtocolEvent

    data class MembersKicked(val uids: List<Int>) : RoomProtocolEvent

    data class OwnerChanged(val ownerUid: Int) : RoomProtocolEvent

    data object RoomClosed : RoomProtocolEvent

    data class MembersSnapshot(val members: List<RoomMember>) : RoomProtocolEvent

    /** `rd` desktop-state rows; these update appearances without replacing online flags. */
    data class MemberStates(val patches: List<RoomMemberPatch>) : RoomProtocolEvent

    data class MemberUpdated(val patch: RoomMemberPatch) : RoomProtocolEvent

    data class MembersTapped(val uids: List<Int>) : RoomProtocolEvent

    data class MemberEmote(val uid: Int, val emoteId: Int) : RoomProtocolEvent

    data class ForcedDisconnect(val code: Int?) : RoomProtocolEvent

    data class ServerError(val message: String) : RoomProtocolEvent
}

/**
 * Pure codec for the server's Socket.IO v2 / Engine.IO v3 text protocol and
 * tolerant room payload parsing. Kept Android-free for unit tests.
 */
object RoomProtocol {
    const val ENGINE_IO_VERSION = "3"
    private val json = Json {
        isLenient = true
        ignoreUnknownKeys = true
        coerceInputValues = true
    }

    fun socketUrl(baseUrl: String, token: String?, rm: String?): String? {
        val origin = baseUrl.trim().trimEnd('/').toHttpUrlOrNull() ?: return null
        val secure = origin.scheme.equals("https", ignoreCase = true)
        val builder = origin.newBuilder()
            .addPathSegments("socket.io/")
            .query(null)
        if (!token.isNullOrBlank()) builder.addQueryParameter("token", token)
        if (!rm.isNullOrBlank()) builder.addQueryParameter("rm", rm)
        builder.addQueryParameter("EIO", ENGINE_IO_VERSION)
        builder.addQueryParameter("transport", "websocket")
        val http = builder.build().toString()
        return if (secure) {
            "wss" + http.removePrefix("https")
        } else {
            "ws" + http.removePrefix("http")
        }
    }

    fun encodeEvent(name: String, args: List<JsonElement> = emptyList(), ackId: Int? = null): String {
        val array = buildJsonArray {
            add(JsonPrimitive(name))
            args.forEach { add(it) }
        }
        return buildString {
            append("42")
            if (ackId != null) append(ackId)
            append(array)
        }
    }

    fun parseFrame(raw: String): SocketFrame {
        if (raw.isEmpty()) return SocketFrame.Malformed(raw)
        return when (raw[0]) {
            '0' -> SocketFrame.Open(raw.drop(1))
            '1' -> SocketFrame.Disconnected
            '2' -> SocketFrame.Ping
            '3' -> SocketFrame.Pong
            '4' -> parseSocketPacket(raw.substring(1), raw)
            '5' -> SocketFrame.Upgrade
            '6' -> SocketFrame.Noop
            else -> SocketFrame.Malformed(raw)
        }
    }

    private fun parseSocketPacket(packet: String, raw: String): SocketFrame {
        if (packet.isEmpty()) return SocketFrame.Malformed(raw)
        val rest = stripNamespace(packet.substring(1))
        return when (packet[0]) {
            '0' -> SocketFrame.Connected
            '1' -> SocketFrame.Disconnected
            '2' -> parseEvent(rest, raw)
            '3' -> parseAck(rest, raw)
            '4' -> SocketFrame.SocketError(parseJsonOrNull(rest), raw)
            else -> SocketFrame.Malformed(raw)
        }
    }

    private fun stripNamespace(payload: String): String {
        if (!payload.startsWith("/")) return payload
        val comma = payload.indexOf(',')
        return if (comma >= 0) payload.substring(comma + 1) else payload
    }

    private fun parseEvent(rest: String, raw: String): SocketFrame {
        val (ackId, arrayText) = splitAckId(rest, required = false)
            ?: return SocketFrame.Malformed(raw)
        val array = parseArray(arrayText) ?: return SocketFrame.Malformed(raw)
        val name = (array.firstOrNull() as? JsonPrimitive)
            ?.takeIf { it.isString }
            ?.contentOrNull
            ?: return SocketFrame.Malformed(raw)
        return SocketFrame.Event(name = name, args = array.drop(1), ackId = ackId)
    }

    private fun parseAck(rest: String, raw: String): SocketFrame {
        val (ackId, arrayText) = splitAckId(rest, required = true)
            ?: return SocketFrame.Malformed(raw)
        val array = parseArray(arrayText) ?: return SocketFrame.Malformed(raw)
        return SocketFrame.Ack(id = ackId ?: return SocketFrame.Malformed(raw), args = array)
    }

    private fun splitAckId(rest: String, required: Boolean): Pair<Int?, String>? {
        var index = 0
        while (index < rest.length && rest[index].isDigit()) index++
        val id = when {
            index == 0 -> null
            else -> rest.substring(0, index).toIntOrNull() ?: return null
        }
        if (required && id == null) return null
        if (index >= rest.length || rest[index] != '[') return null
        return id to rest.substring(index)
    }

    private fun parseArray(text: String): JsonArray? =
        runCatching { parseJsonOrNull(text) as? JsonArray }.getOrNull()

    private fun parseJsonOrNull(text: String): JsonElement? =
        runCatching { json.parseToJsonElement(text) }.getOrNull()

    fun parseAckEnvelope(element: JsonElement?, requireSocketCode: Boolean = false): RoomAckEnvelope? {
        val obj = element as? JsonObject ?: return null
        if (!requireSocketCode && "c" !in obj && "code" !in obj) return null
        return RoomAckEnvelope(
            code = if (requireSocketCode || "c" in obj) obj.int("c") else obj.int("code"),
            // `rd` acks place the desktop rows in a top-level `l` array next to
            // the code instead of wrapping them in `d`: {"c":0,"l":[{a,b,c,n}]}.
            data = obj["d"] ?: obj["data"] ?: obj.takeIf { it["l"] is JsonArray },
            message = obj.string("message") ?: obj.string("msg"),
            requestId = obj.string("request_id") ?: obj.string("requestId") ?: obj.string("x-request-id"),
        )
    }

    fun parseRoomSnapshot(data: JsonElement?): RoomSnapshot? {
        val obj = data as? JsonObject ?: return null
        val roomNo = roomNoOf(obj) ?: return null
        val rows = obj["m"] as? JsonArray ?: return null
        val members = rows.map { row ->
            val obj = row as? JsonObject ?: return null
            val member = parseMember(obj) ?: return null
            if ("u" in obj && obj.int("u") != member.uid) return null
            // Display aliases from realtime events cannot grant owner privileges in a roster.
            member.copy(isOwner = obj.flag("o") == true && obj.int("u") == member.uid)
        }
        if (members.distinctBy { it.uid }.size != members.size) return null
        // `p` is numeric on the wire; missing or unrecognised values are not private rooms.
        return RoomSnapshot(
            roomNo = roomNo,
            isPublic = obj.flag("p"),
            members = members,
        )
    }

    fun parseMembers(data: JsonElement?): List<RoomMember> = when (data) {
        is JsonArray -> data.mapNotNull { parseMember(it) }
        is JsonObject -> {
            val nested = (data["m"] as? JsonArray)
                ?: (data["d"] as? JsonArray)
                ?: (data["l"] as? JsonArray)
            when {
                nested != null -> nested.mapNotNull { parseMember(it) }
                else -> listOfNotNull(parseMember(data))
            }
        }

        else -> emptyList()
    }

    fun parseMember(element: JsonElement?, defaultOnline: Boolean = true): RoomMember? {
        val obj = element as? JsonObject ?: return null
        val uid = obj.int("a") ?: obj.int("u") ?: obj.int("uid") ?: return null
        if (uid <= 0) return null
        return RoomMember(
            uid = uid,
            nickname = obj.string("n") ?: obj.string("name") ?: "",
            roleId = obj.int("b") ?: obj.int("role") ?: 0,
            accessoryId = obj.int("c") ?: obj.int("accessory") ?: 0,
            online = obj.bool("l") ?: obj.bool("online") ?: defaultOnline,
            isOwner = obj.bool("o") ?: obj.bool("owner") ?: false,
        )
    }

    fun parseProtocolEvent(event: SocketFrame.Event): RoomProtocolEvent? =
        when (event.name) {
            "rj" -> parseMember(event.args.firstOrNull())
                ?.let { RoomProtocolEvent.MemberJoined(it) }

            "rl" -> uidOf(event.args.firstOrNull())
                ?.let { RoomProtocolEvent.MemberLeft(it) }

            "ro" -> uidOf(event.args.firstOrNull())
                ?.let { RoomProtocolEvent.MemberOffline(it) }

            "rk" -> uidListOf(event.args.firstOrNull())
                .takeIf { it.isNotEmpty() }
                ?.let { RoomProtocolEvent.MembersKicked(it) }

            "rt" -> ownerUidOf(event.args.firstOrNull())
                ?.let { RoomProtocolEvent.OwnerChanged(it) }

            "rs" -> RoomProtocolEvent.RoomClosed

            "rd" -> parseDesktopEvent(event.args.firstOrNull())

            "rc" -> parseStateEvent(event.args.firstOrNull())

            "ru" -> parseEmoteEvent(event.args.firstOrNull())

            "fd" -> forcedDisconnect(event.args.firstOrNull())

            else -> null
        }

    fun parseDesktopEvent(payload: JsonElement?): RoomProtocolEvent? {
        val patches = parseDesktopPatches(payload, 0)
        if (patches.isEmpty()) return null
        return if (patches.size == 1 && payload is JsonObject && payload.containsKey("a")) {
            RoomProtocolEvent.MemberUpdated(patches.single())
        } else {
            RoomProtocolEvent.MemberStates(patches)
        }
    }

    private fun parseDesktopPatches(payload: JsonElement?, depth: Int): List<RoomMemberPatch> {
        if (payload == null || depth > 4) return emptyList()
        return when (payload) {
            is JsonArray -> payload.flatMap { element ->
                val obj = element as? JsonObject
                when {
                    obj == null -> emptyList()
                    obj.containsKey("a") -> listOfNotNull(parseMemberPatch(obj))
                    else -> parseDesktopPatches(obj, depth + 1)
                }
            }

            is JsonObject -> {
                if (payload.containsKey("a")) {
                    listOfNotNull(parseMemberPatch(payload))
                } else {
                    val nested = listOf("d", "l", "m").firstNotNullOfOrNull { key ->
                        when (val child = payload[key]) {
                            is JsonArray, is JsonObject -> child
                            else -> null
                        }
                    }
                    if (nested != null) parseDesktopPatches(nested, depth + 1) else emptyList()
                }
            }

            else -> emptyList()
        }
    }

    private fun parseStateEvent(payload: JsonElement?): RoomProtocolEvent? {
        val obj = payload as? JsonObject ?: return null
        return when (val target = obj["a"]) {
            is JsonPrimitive -> {
                if (target.isString) {
                    val uids = target.contentOrNull.orEmpty()
                        .split('|')
                        .mapNotNull { it.trim().toIntOrNull() }
                        .filter { it > 0 }
                        .distinct()
                    if (uids.isEmpty()) null else RoomProtocolEvent.MembersTapped(uids)
                } else {
                    parseMemberPatch(obj)?.let { RoomProtocolEvent.MemberUpdated(it.copy(online = true)) }
                }
            }

            else -> null
        }
    }

    private fun parseMemberPatch(obj: JsonObject): RoomMemberPatch? {
        val uid = obj.int("a") ?: obj.int("u") ?: return null
        if (uid <= 0) return null
        val nickname = obj.string("n")?.takeIf { it.isNotBlank() }
        val roleId = obj.int("b")?.takeIf { it > 0 }
        val accessoryId = obj.int("c")?.takeIf { it >= 0 }
        val online = obj.bool("l") ?: obj.bool("online")
        val owner = obj.bool("o")
        return RoomMemberPatch(
            uid = uid,
            nickname = nickname,
            roleId = roleId,
            accessoryId = accessoryId,
            online = online,
            isOwner = owner,
        )
    }

    private fun parseEmoteEvent(payload: JsonElement?): RoomProtocolEvent? {
        val obj = payload as? JsonObject ?: return null
        val uid = obj.int("u") ?: obj.int("a") ?: return null
        val emoteId = obj.int("e") ?: obj.int("emote") ?: return null
        if (uid <= 0 || emoteId <= 0) return null
        return RoomProtocolEvent.MemberEmote(uid, emoteId)
    }

    private fun forcedDisconnect(payload: JsonElement?): RoomProtocolEvent {
        val obj = payload as? JsonObject
        return RoomProtocolEvent.ForcedDisconnect(obj?.int("c") ?: obj?.int("code"))
    }

    private fun uidOf(payload: JsonElement?): Int? {
        return when (payload) {
            is JsonPrimitive -> payload.intValue()
            is JsonObject -> payload.int("a") ?: payload.int("u") ?: payload.int("uid")
            else -> null
        }?.takeIf { it > 0 }
    }

    private fun ownerUidOf(payload: JsonElement?): Int? {
        val obj = payload as? JsonObject ?: return null
        // The PC `rt` handler marks the recipient `o` as owner, never the actor `a`.
        val actor = obj.int("a")?.takeIf { it > 0 } ?: return null
        return obj.int("o")?.takeIf { it > 0 && it != actor }
    }

    private fun uidListOf(payload: JsonElement?): List<Int> {
        // A server broadcast uses an array. Never treat an echoed outgoing scalar as a removal.
        val list = (payload as? JsonObject)?.get("u") as? JsonArray ?: return emptyList()
        return list.map { element ->
            (element as? JsonPrimitive)?.intValue()?.takeIf { it > 0 } ?: return emptyList()
        }.distinct()
    }

    fun errorFromSocketPayload(payload: JsonElement?, fallback: String): ApiError {
        val envelope = parseAckEnvelope(payload)
        if (envelope != null) {
            return if (envelope.isSuccess) {
                ApiError(kind = ApiErrorKind.BUSINESS, detail = fallback)
            } else {
                envelope.toError()
            }
        }
        val obj = payload as? JsonObject
        val code = obj?.int("code") ?: obj?.int("c")
        val message = obj?.string("message") ?: obj?.string("msg")
        return ApiError(
            kind = if (code != null) ApiErrorKind.BUSINESS else ApiErrorKind.TRANSIENT,
            code = code,
            serverMessage = message,
            detail = if (message.isNullOrBlank()) fallback else null,
        )
    }

    fun roomNoOf(data: JsonElement?): String? {
        return when (data) {
            is JsonPrimitive -> data.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            is JsonObject -> (data.string("room_no") ?: data.string("roomNo") ?: data.string("r"))
                ?.takeIf { it.isNotEmpty() }
            else -> null
        }
    }

    private fun JsonObject.int(key: String): Int? =
        (this[key] as? JsonPrimitive)?.intValue()

    private fun JsonObject.string(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull?.trim()

    /** Privileged controls use only the 0/1 wire flags seen in room snapshots. */
    private fun JsonObject.flag(key: String): Boolean? =
        (this[key] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull?.takeIf { it == 0 || it == 1 }?.let { it == 1 }

    private fun JsonObject.bool(key: String): Boolean? =
        (this[key] as? JsonPrimitive)?.boolValue()

    private fun JsonPrimitive.intValue(): Int? =
        intOrNull ?: contentOrNull?.trim()?.toIntOrNull()

    private fun JsonPrimitive.boolValue(): Boolean? {
        booleanOrNull?.let { return it }
        return when (contentOrNull?.trim()?.lowercase()) {
            "1", "true", "yes" -> true
            "0", "false", "no" -> false
            else -> null
        }
    }
}
