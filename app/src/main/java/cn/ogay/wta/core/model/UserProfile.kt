package cn.ogay.wta.core.model

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.nullable
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull

/** Accepts either JSON numbers or numeric strings for the server click counters. */
object FlexibleLongSerializer : KSerializer<Long?> by Long.serializer().nullable {
    /** An unreadable count is unknown, not a real zero that can serve as a write baseline. */
    override fun deserialize(decoder: Decoder): Long? {
        val json = decoder as? JsonDecoder ?: return Long.serializer().nullable.deserialize(decoder)
        val primitive = json.decodeJsonElement() as? JsonPrimitive
        return primitive?.longOrNull ?: primitive?.contentOrNull?.trim()?.toLongOrNull()
    }
}

@Serializable
data class AppearanceSlot(
    val id: Int = 0,
    val name: String = "",
    val x: Int = 0,
    val y: Int = 0,
    @SerialName("my_x") val myX: Int = 0,
    @SerialName("my_y") val myY: Int = 0,
)

@Serializable
data class UserProfile(
    val id: Long = 0,
    val cuid: String = "",
    val nickname: String = "",
    @SerialName("player_id") val playerId: String = "",
    @SerialName("role_id") val roleId: String = "",
    @SerialName("room_no") val roomNo: String = "",
    val character: AppearanceSlot? = null,
    val accessory: AppearanceSlot? = null,
    val emote: List<AppearanceSlot> = emptyList(),
    @SerialName("total_click_count")
    @Serializable(with = FlexibleLongSerializer::class)
    val totalClickCount: Long? = null,
    @SerialName("total_click_consume")
    @Serializable(with = FlexibleLongSerializer::class)
    val totalClickConsume: Long? = null,
    @SerialName("left_treasure_chest")
    @Serializable(with = FlexibleLongSerializer::class)
    val leftTreasureChest: Long? = null,
    @SerialName("right_treasure_chest")
    @Serializable(with = FlexibleLongSerializer::class)
    val rightTreasureChest: Long? = null,
) {
    val displayName: String
        get() = nickname.takeIf { it.isNotBlank() } ?: playerId.takeIf { it.isNotBlank() } ?: "玩家"

    /**
     * Server-side balance. Device-local pending clicks belong to the opted-in counter,
     * never to the profile used by account writes.
     */
    val availableClicks: Long?
        get() = totalClickCount?.let(::balanceFor)

    /** Use the same clamped balance for confirmed and locally projected totals. */
    internal fun balanceFor(total: Long): Long =
        (total.coerceAtLeast(0L) - (totalClickConsume ?: 0L).coerceAtLeast(0L)).coerceAtLeast(0L)

    /** Appearance writes may omit the click counters; keep the last known values in that case. */
    fun preserveClickCountsFrom(previous: UserProfile?): UserProfile =
        if (previous == null) this else copy(
            totalClickCount = totalClickCount ?: previous.totalClickCount,
            totalClickConsume = totalClickConsume ?: previous.totalClickConsume,
            leftTreasureChest = leftTreasureChest ?: previous.leftTreasureChest,
            rightTreasureChest = rightTreasureChest ?: previous.rightTreasureChest,
        )
}
