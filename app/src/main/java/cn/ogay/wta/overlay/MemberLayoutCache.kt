package cn.ogay.wta.overlay

import cn.ogay.wta.core.data.MemberPosition
import cn.ogay.wta.core.data.RoomOverlayConfig
import cn.ogay.wta.core.model.RoomConnectionState
import cn.ogay.wta.core.model.RoomMember
import cn.ogay.wta.core.model.RoomUiState
import cn.ogay.wta.overlay.PetOverlayGeometry.PixelArea
import cn.ogay.wta.overlay.PetOverlayGeometry.PixelPoint
import cn.ogay.wta.overlay.PetOverlayGeometry.PixelSize

/** Page notices, sync metadata and permissions do not alter the member artwork or layout. */
internal fun RoomUiState.samePetWindows(other: RoomUiState): Boolean =
    roomNo == other.roomNo && selfUid == other.selfUid && connection == other.connection && members == other.members

/** Keep roster order and retire departed or individually hidden members even during temporary hiding. */
internal fun RoomUiState.petMembers(config: RoomOverlayConfig): Map<Int, RoomMember> {
    if (!inRoom || connection != RoomConnectionState.Connected || config.onlyShowSelf) return emptyMap()
    return buildMap {
        for (member in members) {
            if (member.online && member.roleId > 0 && config.isMemberPetVisible(member.uid, selfUid)) {
                put(member.uid, member)
            }
        }
    }
}

/** Keep only the last packing, never a history of members, views or bitmaps. Used on the service thread. */
internal class MemberLayoutCache {
    /** Set equality ignores iteration order, but automatic placement follows roster order. */
    private data class Inputs(
        val order: List<Int>, val area: PixelArea, val size: PixelSize, val density: Float,
        val self: PixelArea?, val saved: Map<Int, MemberPosition>, val dragging: Map<Int, PixelPoint>,
    )

    private var previous: Inputs? = null
    private var points: Map<Int, PixelPoint> = emptyMap()

    /** Reuse geometry across nickname, artwork and other non-spatial changes. */
    fun positions(
        uids: Set<Int>, area: PixelArea, size: PixelSize, density: Float,
        self: PixelArea?, saved: Map<Int, MemberPosition>, dragging: Map<Int, PixelPoint>,
    ): Map<Int, PixelPoint> {
        val next = Inputs(uids.toList(), area, size, density, self, saved, dragging)
        if (next != previous) {
            points = RoomPetOverlayGeometry.positions(uids, area, size, density, self, saved, dragging)
            previous = next
        }
        return points
    }

    /** Forget anchors when the room has no displayed members. */
    fun clear() {
        previous = null
        points = emptyMap()
    }
}
