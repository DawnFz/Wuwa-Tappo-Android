package cn.ogay.wta.core.data

import cn.ogay.wta.core.model.ApiCodes
import cn.ogay.wta.core.model.AssetType
import cn.ogay.wta.core.model.BagAsset
import cn.ogay.wta.core.model.CatalogIndex
import cn.ogay.wta.core.model.ChestOpenResult
import cn.ogay.wta.core.model.ChestReward
import cn.ogay.wta.core.model.ChestSlotSnapshot
import cn.ogay.wta.core.model.Rarity
import cn.ogay.wta.core.network.ApiError
import java.util.Locale
import kotlin.math.ceil

/** Pure timing, eligibility, reward resolution and error-formatting rules for chests. */
object ChestRules {
    const val COST = 1_000L
    const val TWO_CHEST_THRESHOLD = 2_000L
    const val COOLDOWN_MS = 30L * 60L * 1_000L

    fun remainingMs(
        nextOpenEpochMs: Long?,
        serverNowMs: Long?,
        localDeadlineElapsedMs: Long?,
        elapsedNowMs: Long,
    ): Long {
        if (localDeadlineElapsedMs != null) {
            return (localDeadlineElapsedMs - elapsedNowMs).coerceAtLeast(0L)
        }
        if (nextOpenEpochMs == null || nextOpenEpochMs <= 0L || serverNowMs == null || serverNowMs <= 0L) {
            return 0L
        }
        return (nextOpenEpochMs - serverNowMs).coerceAtLeast(0L)
    }

    fun formatCountdown(remainingMs: Long): String {
        if (remainingMs <= 0L) return ""
        val totalSeconds = ceil(remainingMs / 1000.0).toLong().coerceAtLeast(0L)
        val minutes = totalSeconds / 60L
        val seconds = totalSeconds % 60L
        return String.format(Locale.US, "%02d:%02d", minutes, seconds)
    }

    fun progress(remainingMs: Long, totalCooldownMs: Long): Float {
        if (remainingMs <= 0L || totalCooldownMs <= 0L) return 0f
        return (remainingMs.toFloat() / totalCooldownMs.toFloat()).coerceIn(0f, 1f)
    }

    fun isDuplicate(
        assetId: Int,
        assetType: String?,
        assetName: String?,
        preOpenBags: List<BagAsset>,
        bagsLoaded: Boolean,
    ): Boolean? {
        if (!bagsLoaded) return null
        if (assetId > 0 && preOpenBags.any { it.assetId == assetId && it.quantity > 0 }) {
            return true
        }
        val normalizedName = assetName?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (normalizedName.isEmpty()) return false
        val targetType = AssetType.fromApiName(assetType)
        return preOpenBags.any { bag ->
            if (bag.quantity <= 0) return@any false
            if (bag.assetName.trim().lowercase(Locale.ROOT) != normalizedName) return@any false
            targetType == null || bag.type == null || bag.type == targetType
        }
    }

    fun resolveReward(
        result: ChestOpenResult,
        index: CatalogIndex?,
        preOpenBags: List<BagAsset>,
        bagsLoaded: Boolean,
    ): ChestReward {
        val type = AssetType.fromApiName(result.assetType)
        val bag = preOpenBags.firstOrNull {
            it.assetId == result.assetId && it.quantity > 0 && (type == null || it.type == type)
        }
        val resolvedType = type ?: bag?.type
        val item = if (resolvedType == null) {
            index?.itemById(result.assetId)
        } else {
            index?.item(resolvedType, result.assetId)
        }
        val rarity = item?.rarity?.takeUnless { it == Rarity.UNKNOWN }
            ?: Rarity.fromApi(result.rarity).takeUnless { it == Rarity.UNKNOWN }
            ?: bag?.rarityValue
            ?: Rarity.UNKNOWN
        val name = item?.displayName?.takeIf { it.isNotBlank() }
            ?: result.assetName?.takeIf { it.isNotBlank() }
            ?: bag?.assetName?.takeIf { it.isNotBlank() }
        val duplicate = isDuplicate(result.assetId, result.assetType, result.assetName, preOpenBags, bagsLoaded)
        return ChestReward(
            place = result.place,
            assetId = result.assetId,
            name = name,
            type = resolvedType ?: item?.type,
            rarity = rarity,
            imageUrl = item?.thumbnail?.url ?: item?.image?.url,
            clickConsume = result.clickConsume,
            isDuplicate = duplicate,
        )
    }

    /** Matches the PC overlay visibility rules for left and right chest anchors. */
    fun overlayVisibility(
        left: ChestSlotSnapshot,
        right: ChestSlotSnapshot,
        availableClicks: Long?,
        clockReady: Boolean,
        alwaysShowChest: Boolean,
    ): Pair<Boolean, Boolean> {
        if (!clockReady || availableClicks == null || availableClicks < COST) {
            return false to false
        }
        if (availableClicks < TWO_CHEST_THRESHOLD) {
            return if (left.ready) {
                true to false
            } else {
                false to (right.ready || alwaysShowChest)
            }
        }
        val showLeft = left.ready || alwaysShowChest
        val showRight = right.ready || alwaysShowChest
        return showLeft to showRight
    }

    fun formatError(error: ApiError): String {
        if (!error.serverMessage.isNullOrBlank()) return error.displayText()
        val fallback = when (error.code) {
            ApiCodes.CHEST_CLICK_INVALID -> "客户端点击数异常"
            ApiCodes.CHEST_UNAVAILABLE -> "暂无可开启的宝箱"
            ApiCodes.CHEST_INSUFFICIENT_CLICKS -> "剩余点击数不足"
            ApiCodes.CHEST_COOLDOWN -> "宝箱冷却中"
            ApiCodes.CHEST_ACTIVITY_NOT_STARTED -> "活动未开始"
            else -> return error.displayText()
        }
        return error.copy(serverMessage = fallback).displayText()
    }
}
