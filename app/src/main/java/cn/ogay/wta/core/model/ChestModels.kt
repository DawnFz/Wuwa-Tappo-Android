package cn.ogay.wta.core.model

import cn.ogay.wta.core.data.ChestRules

/** Two independent chest anchors supported by the server and PC client. */
enum class ChestPlace(val apiValue: String) {
    LEFT("left"),
    RIGHT("right"),
}

/** Raw result parsed from POST /api/frontend/chests/open. */
data class ChestOpenResult(
    val place: ChestPlace,
    val assetId: Int,
    val assetName: String? = null,
    val assetType: String? = null,
    val rarity: String? = null,
    val clickConsume: Long,
    val leftNextTimeMs: Long? = null,
    val rightNextTimeMs: Long? = null,
)

/** Resolved reward ready to render in either the in-app dialog or the overlay bubble. */
data class ChestReward(
    val place: ChestPlace,
    val assetId: Int,
    val name: String?,
    val type: AssetType?,
    val rarity: Rarity,
    val imageUrl: String?,
    val clickConsume: Long,
    val isDuplicate: Boolean?,
)

/** Point-in-time snapshot of a single chest slot. */
data class ChestSlotSnapshot(
    val place: ChestPlace,
    val remainingMs: Long,
    val totalCooldownMs: Long,
    val ready: Boolean,
    val canOpen: Boolean,
    val opening: Boolean,
) {
    val progress: Float
        get() = ChestRules.progress(remainingMs, totalCooldownMs)

    val countdownText: String
        get() = ChestRules.formatCountdown(remainingMs)
}

/** Combined state rendered by the Bag chest bar and the desktop pet overlay. */
data class ChestPanelState(
    val clockReady: Boolean,
    val clockSyncing: Boolean,
    val availableClicks: Long?,
    val left: ChestSlotSnapshot,
    val right: ChestSlotSnapshot,
) {
    companion object {
        fun initial(): ChestPanelState = ChestPanelState(
            clockReady = false,
            clockSyncing = false,
            availableClicks = null,
            left = ChestSlotSnapshot(ChestPlace.LEFT, 0L, 0L, ready = false, canOpen = false, opening = false),
            right = ChestSlotSnapshot(ChestPlace.RIGHT, 0L, 0L, ready = false, canOpen = false, opening = false),
        )
    }
}
