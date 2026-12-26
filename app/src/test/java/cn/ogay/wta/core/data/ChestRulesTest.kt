package cn.ogay.wta.core.data

import cn.ogay.wta.core.model.ApiCodes
import cn.ogay.wta.core.model.BagAsset
import cn.ogay.wta.core.model.ChestPlace
import cn.ogay.wta.core.model.ChestSlotSnapshot
import cn.ogay.wta.core.network.ApiError
import cn.ogay.wta.core.network.ApiErrorKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChestRulesTest {
    @Test
    fun remainingMsPrefersLocalMonotonicDeadlineThenServerClock() {
        assertEquals(45_000L, ChestRules.remainingMs(nextOpenEpochMs = 1_000L, serverNowMs = 500L, localDeadlineElapsedMs = 50_000L, elapsedNowMs = 5_000L))
        assertEquals(0L, ChestRules.remainingMs(nextOpenEpochMs = 1_000L, serverNowMs = 500L, localDeadlineElapsedMs = 4_000L, elapsedNowMs = 5_000L))
        assertEquals(12_000L, ChestRules.remainingMs(nextOpenEpochMs = 112_000L, serverNowMs = 100_000L, localDeadlineElapsedMs = null, elapsedNowMs = 0L))
        assertEquals(0L, ChestRules.remainingMs(nextOpenEpochMs = null, serverNowMs = 100_000L, localDeadlineElapsedMs = null, elapsedNowMs = 0L))
        assertEquals(0L, ChestRules.remainingMs(nextOpenEpochMs = 112_000L, serverNowMs = null, localDeadlineElapsedMs = null, elapsedNowMs = 0L))
    }

    @Test
    fun formatCountdownAndProgressMatchExpectedBounds() {
        assertEquals("", ChestRules.formatCountdown(0L))
        assertEquals("", ChestRules.formatCountdown(-10L))
        assertEquals("00:01", ChestRules.formatCountdown(1L))
        assertEquals("00:02", ChestRules.formatCountdown(1_001L))
        assertEquals("30:00", ChestRules.formatCountdown(30L * 60L * 1_000L))
        assertEquals(0f, ChestRules.progress(0L, 1_000L), 0f)
        assertEquals(0f, ChestRules.progress(500L, 0L), 0f)
        assertEquals(0.5f, ChestRules.progress(500L, 1_000L), 0.0001f)
        assertEquals(1f, ChestRules.progress(1_500L, 1_000L), 0f)
    }

    @Test
    fun isDuplicateChecksIdThenNormalizedNameAndHandlesUnloadedBags() {
        val bags = listOf(
            BagAsset(assetId = 10, assetType = "character_skin", assetName = "Alpha", quantity = 1),
            BagAsset(assetId = 20, assetType = "emote", assetName = "Wave", quantity = 0),
        )
        assertNull(ChestRules.isDuplicate(10, "character_skin", "Alpha", bags, bagsLoaded = false))
        assertEquals(true, ChestRules.isDuplicate(10, "character_skin", "Other", bags, bagsLoaded = true))
        assertEquals(true, ChestRules.isDuplicate(99, "character_skin", "  alpha ", bags, bagsLoaded = true))
        assertEquals(false, ChestRules.isDuplicate(99, "emote", "alpha", bags, bagsLoaded = true))
        assertEquals(false, ChestRules.isDuplicate(20, "emote", "Wave", bags, bagsLoaded = true))
    }

    @Test
    fun overlayVisibilityMatchesPcThresholdAndAlwaysShowRules() {
        val readyLeft = slot(ChestPlace.LEFT, ready = true)
        val coolLeft = slot(ChestPlace.LEFT, ready = false, remaining = 5_000L)
        val readyRight = slot(ChestPlace.RIGHT, ready = true)
        val coolRight = slot(ChestPlace.RIGHT, ready = false, remaining = 5_000L)

        assertEquals(false to false, ChestRules.overlayVisibility(readyLeft, readyRight, 1_500L, clockReady = false, alwaysShowChest = true))
        assertEquals(false to false, ChestRules.overlayVisibility(readyLeft, readyRight, 999L, clockReady = true, alwaysShowChest = true))

        // 1000..1999: at most one slot
        assertEquals(true to false, ChestRules.overlayVisibility(readyLeft, readyRight, 1_000L, clockReady = true, alwaysShowChest = true))
        assertEquals(false to true, ChestRules.overlayVisibility(coolLeft, readyRight, 1_000L, clockReady = true, alwaysShowChest = false))
        assertEquals(false to false, ChestRules.overlayVisibility(coolLeft, coolRight, 1_500L, clockReady = true, alwaysShowChest = false))
        assertEquals(false to true, ChestRules.overlayVisibility(coolLeft, coolRight, 1_500L, clockReady = true, alwaysShowChest = true))

        // >= 2000: both independent
        assertEquals(true to true, ChestRules.overlayVisibility(readyLeft, readyRight, 2_000L, clockReady = true, alwaysShowChest = false))
        assertEquals(false to true, ChestRules.overlayVisibility(coolLeft, readyRight, 2_000L, clockReady = true, alwaysShowChest = false))
        assertEquals(true to true, ChestRules.overlayVisibility(coolLeft, coolRight, 2_000L, clockReady = true, alwaysShowChest = true))
    }

    @Test
    fun formatErrorUsesFallbackForKnownCodesAndPreservesServerMessage() {
        val withServer = ApiError(
            kind = ApiErrorKind.BUSINESS,
            code = ApiCodes.CHEST_COOLDOWN,
            serverMessage = "自定义冷却提示",
            requestId = "req-1",
        )
        assertEquals("自定义冷却提示 [70006:req-1]", ChestRules.formatError(withServer))

        val codes = mapOf(
            ApiCodes.CHEST_CLICK_INVALID to "客户端点击数异常",
            ApiCodes.CHEST_UNAVAILABLE to "暂无可开启的宝箱",
            ApiCodes.CHEST_INSUFFICIENT_CLICKS to "剩余点击数不足",
            ApiCodes.CHEST_COOLDOWN to "宝箱冷却中",
            ApiCodes.CHEST_ACTIVITY_NOT_STARTED to "活动未开始",
        )
        for ((code, expected) in codes) {
            val formatted = ChestRules.formatError(ApiError(kind = ApiErrorKind.BUSINESS, code = code, requestId = "r"))
            assertTrue(formatted.contains(expected))
            assertTrue(formatted.contains("[$code:r]"))
        }
        assertFalse(ChestRules.formatError(ApiError(kind = ApiErrorKind.BUSINESS, code = 99999, detail = "x")).contains("宝箱"))
    }

    private fun slot(place: ChestPlace, ready: Boolean, remaining: Long = 0L) = ChestSlotSnapshot(
        place = place,
        remainingMs = remaining,
        totalCooldownMs = if (remaining > 0L) ChestRules.COOLDOWN_MS else 0L,
        ready = ready,
        canOpen = ready,
        opening = false,
    )
}
