package cn.ogay.wta.core.data

import cn.ogay.wta.core.model.RoomConnectionState
import cn.ogay.wta.core.model.RoomMember
import cn.ogay.wta.core.model.RoomSnapshot
import cn.ogay.wta.core.model.RoomSyncPhase
import cn.ogay.wta.core.model.RoomUiState

/** Pure membership/owner transitions for room snapshots and realtime events. */
object RoomStateReducer {
    fun snapshot(state: RoomUiState, snapshot: RoomSnapshot): RoomUiState {
        // A fresh roster is authoritative; old appearances can be merged, ownership cannot.
        val ownerUid = snapshot.members.singleOrNull { it.isOwner }?.uid ?: 0
        return state.withMembership(mergeAppearance(state.members, snapshot.members), ownerUid).copy(
            roomNo = snapshot.roomNo,
            isPublic = snapshot.isPublic,
            connection = RoomConnectionState.Connected,
            error = null,
        )
    }

    fun members(state: RoomUiState, members: List<RoomMember>): RoomUiState {
        val ownerUid = members.singleOrNull { it.isOwner }?.uid ?: 0
        return state.withMembership(mergeAppearance(state.members, members), ownerUid).copy(
            connection = RoomConnectionState.Connected,
            error = null,
        )
    }

    fun event(state: RoomUiState, event: RoomProtocolEvent): RoomUiState = when (event) {
        is RoomProtocolEvent.MemberJoined -> state.withMembership(upsert(state.members, event.member)).copy(
            connection = RoomConnectionState.Connected,
            error = null,
        )

        is RoomProtocolEvent.MemberLeft -> state.withMembership(state.members.filterNot { it.uid == event.uid })

        is RoomProtocolEvent.MemberOffline -> state.copy(
            members = state.members.map {
                if (it.uid == event.uid) it.copy(online = false) else it
            },
        )

        is RoomProtocolEvent.MembersKicked -> state.withMembership(state.members.filterNot { it.uid in event.uids })

        is RoomProtocolEvent.OwnerChanged -> state.withMembership(state.members, event.ownerUid).copy(
            isPublic = if (event.ownerUid == state.selfUid) null else state.isPublic,
        )

        RoomProtocolEvent.RoomClosed -> state.copy(
            roomNo = null,
            isPublic = null,
            ownerUid = 0,
            members = emptyList(),
            connection = RoomConnectionState.Disconnected,
            loading = false,
            error = null,
        )

        is RoomProtocolEvent.MembersSnapshot -> members(state, event.members)

        is RoomProtocolEvent.MemberStates -> event.patches.fold(state) { current, patch ->
            applyPatch(current, patch)
        }

        is RoomProtocolEvent.MemberUpdated -> applyPatch(state, event.patch)

        is RoomProtocolEvent.MembersTapped -> state.copy(
            members = state.members.map {
                if (it.uid in event.uids) it.copy(online = true) else it
            },
        )

        is RoomProtocolEvent.MemberEmote,
        is RoomProtocolEvent.ForcedDisconnect,
        is RoomProtocolEvent.ServerError,
        -> state
    }

    private fun applyPatch(state: RoomUiState, patch: RoomMemberPatch): RoomUiState {
        val existing = state.members.firstOrNull { it.uid == patch.uid }
        val merged = when {
            existing != null -> existing.copy(
                nickname = patch.nickname ?: existing.nickname,
                roleId = patch.roleId ?: existing.roleId,
                accessoryId = patch.accessoryId ?: existing.accessoryId,
                online = patch.online ?: existing.online,
            )

            // An `rd` read can beat `rm`, but a late appearance must never resurrect a departed target.
            patch.roleId != null && state.sync.roster != RoomSyncPhase.Ready -> RoomMember(
                uid = patch.uid,
                nickname = patch.nickname.orEmpty(),
                roleId = patch.roleId,
                accessoryId = patch.accessoryId ?: 0,
                online = patch.online ?: true,
            )

            else -> null
        }
        if (merged == null) return state
        return state.copy(members = upsert(state.members, merged))
    }

    /** Membership, unlike cosmetic patches, invalidates existing confirmation dialogs and queued grants. */
    private fun RoomUiState.withMembership(rows: List<RoomMember>, owner: Int = ownerUid): RoomUiState {
        val confirmed = owner.takeIf { uid -> rows.any { it.uid == uid } } ?: 0
        return copy(
            members = normalizeOwner(rows, confirmed),
            ownerUid = confirmed,
            rosterRevision = rosterRevision + 1,
        )
    }

    private fun upsert(members: List<RoomMember>, incoming: RoomMember): List<RoomMember> {
        val index = members.indexOfFirst { it.uid == incoming.uid }
        return if (index < 0) members + incoming else members.toMutableList().apply { set(index, incoming) }
    }

    /** Snapshot rows do not carry appearance; keep any look already delivered by `rd`. */
    private fun mergeAppearance(
        previous: List<RoomMember>,
        incoming: List<RoomMember>,
    ): List<RoomMember> {
        if (previous.isEmpty() || incoming.isEmpty()) return incoming
        val known = previous.associateBy { it.uid }
        return incoming.map { member ->
            val old = known[member.uid]
            if (old == null || member.roleId > 0) {
                member
            } else {
                member.copy(
                    roleId = old.roleId,
                    accessoryId = if (member.accessoryId == 0) old.accessoryId else member.accessoryId,
                )
            }
        }
    }

    private fun normalizeOwner(members: List<RoomMember>, ownerUid: Int): List<RoomMember> =
        if (ownerUid <= 0) {
            members.map { if (it.isOwner) it.copy(isOwner = false) else it }
        } else {
            members.map { it.copy(isOwner = it.uid == ownerUid) }
        }
}
