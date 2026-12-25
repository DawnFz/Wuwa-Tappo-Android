package cn.ogay.wta.core.model

import cn.ogay.wta.core.network.ApiError

/** A member row as delivered by room snapshots and realtime events. */
data class RoomMember(
    val uid: Int,
    val nickname: String = "",
    val roleId: Int = 0,
    val accessoryId: Int = 0,
    val online: Boolean = true,
    val isOwner: Boolean = false,
)

data class RoomSnapshot(
    val roomNo: String,
    val isPublic: Boolean?,
    val members: List<RoomMember>,
)

/** An owner decision only applies to the room, account and membership revision that produced it. */
data class RoomOwnerSession(val roomNo: String, val ownerUid: Int, val revision: Long) {
    /** Compare the full account id, without first narrowing a different account to an Int. */
    fun matches(profile: UserProfile?): Boolean =
        profile != null && profile.id == ownerUid.toLong() && profile.roomNo.trim() == roomNo

    /** Build row targets from the validated roster in one pass, including offline members. */
    fun targetFor(member: RoomMember): RoomMemberTarget? {
        if (member.uid <= 0 || member.uid == ownerUid) return null
        return RoomMemberTarget(this, member.uid, member.nickname)
    }
}

/** A dialog captures the exact person shown rather than a mutable adapter position. */
data class RoomMemberTarget(val room: RoomOwnerSession, val uid: Int, val nickname: String)

enum class RoomConnectionState {
    Disconnected,
    Connecting,
    Connected,
    Reconnecting,
}

/** Lifecycle of one read, separate from the state of the WebSocket. */
enum class RoomSyncPhase { Pending, Ready, Failed }

/** Roster and appearance reads can finish or exhaust their budgets in either order. */
data class RoomSyncState(
    val roster: RoomSyncPhase = RoomSyncPhase.Pending,
    val desktop: RoomSyncPhase = RoomSyncPhase.Pending,
    val error: ApiError? = null,
) {
    val failed: Boolean
        get() = roster == RoomSyncPhase.Failed || desktop == RoomSyncPhase.Failed
}

/**
 * Process-scoped room snapshot exposed to the room page and the member-pet
 * overlay. [roomNo] stays set while the socket is reconnecting so the UI can
 * offer an explicit reconnect; members are cleared when the connection drops.
 */
data class RoomUiState(
    val roomNo: String? = null,
    val isPublic: Boolean? = null,
    val ownerUid: Int = 0,
    val members: List<RoomMember> = emptyList(),
    val connection: RoomConnectionState = RoomConnectionState.Disconnected,
    val loading: Boolean = false,
    val error: ApiError? = null,
    val notice: String? = null,
    val selfUid: Int = 0,
    val sync: RoomSyncState = RoomSyncState(),
    val rosterRevision: Long = 0L,
) {
    val inRoom: Boolean
        get() = roomNo != null

    val isOwner: Boolean
        get() = selfUid > 0 && ownerUid == selfUid && members.singleOrNull { it.isOwner }?.uid == selfUid &&
            members.count { it.uid == selfUid } == 1

    /** Do not expose a toggle or destructive action for a pending or ambiguous owner snapshot. */
    val canSetPublic: Boolean
        get() = !roomNo.isNullOrBlank() && connection == RoomConnectionState.Connected &&
            sync.roster == RoomSyncPhase.Ready && isPublic != null && isOwner

    /** Unlike a badge, this grant is invalidated by a reconnect or a replacement roster. */
    val ownerSession: RoomOwnerSession?
        get() = if (canSetPublic) RoomOwnerSession(requireNotNull(roomNo), selfUid, rosterRevision) else null

    /** Offline members remain in the room; only departures invalidate their membership. */
    fun managementTarget(uid: Int): RoomMemberTarget? {
        val member = members.singleOrNull { it.uid == uid } ?: return null
        return ownerSession?.targetFor(member)
    }

    /** A new owner needs a fresh `p` before making any management decision. */
    val missingPublicFlag: Boolean
        get() = sync.roster == RoomSyncPhase.Ready && isOwner && isPublic == null

    /** Some replies are valid lists but omit the appearance of an online member. */
    val missingDesktop: Boolean
        get() = sync.roster == RoomSyncPhase.Ready && sync.desktop == RoomSyncPhase.Ready &&
            members.any { it.online && it.uid != selfUid && it.roleId <= 0 }

    val canRetrySync: Boolean
        get() = inRoom && connection == RoomConnectionState.Connected &&
            (sync.failed || missingDesktop || missingPublicFlag)
}

/** Transient realtime actions, consumed by the member-pet overlay service. */
sealed interface RoomRealtimeEvent {
    data class MembersTapped(val uids: List<Int>) : RoomRealtimeEvent

    data class MemberEmote(val uid: Int, val emoteId: Int) : RoomRealtimeEvent
}
