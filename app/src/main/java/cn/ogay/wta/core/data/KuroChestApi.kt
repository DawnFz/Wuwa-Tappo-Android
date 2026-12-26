package cn.ogay.wta.core.data

import cn.ogay.wta.core.model.ChestOpenResult
import cn.ogay.wta.core.model.ChestPlace
import cn.ogay.wta.core.network.ApiClient
import cn.ogay.wta.core.network.ApiError
import cn.ogay.wta.core.network.ApiErrorKind
import cn.ogay.wta.core.network.ApiResult
import cn.ogay.wta.core.network.RequestAuth
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

class KuroChestApi(
    private val apiClient: ApiClient,
) : ChestApi {
    override suspend fun openChest(place: ChestPlace, clickNum: Long): ApiResult<ChestOpenResult> {
        val body = buildJsonObject {
            put("place", place.apiValue)
            put("click_num", clickNum)
        }
        return when (val result = apiClient.post(PATH_OPEN_CHEST, body, RequestAuth.Session, retryable = false)) {
            is ApiResult.Failure -> result
            is ApiResult.Success -> parseResult(place, result.value)
        }
    }

    private fun parseResult(place: ChestPlace, data: JsonElement?): ApiResult<ChestOpenResult> {
        val obj = data as? JsonObject
            ?: return ApiResult.Failure(parseFailure("宝箱响应格式无效"))
        val assetId = obj.intValue("asset_id") ?: 0
        if (assetId <= 0) {
            return ApiResult.Failure(parseFailure("宝箱奖励信息无效，请刷新背包核对"))
        }
        val clickConsume = obj.longValue("click_consume") ?: 0L
        if (clickConsume <= 0L) {
            return ApiResult.Failure(parseFailure("宝箱消耗点击数异常，请刷新资料核对"))
        }
        val rarity = obj.stringValue("rarity_type")?.ifBlank { null }
            ?: obj.stringValue("rarity")?.ifBlank { null }
        return ApiResult.Success(
            ChestOpenResult(
                place = place,
                assetId = assetId,
                assetName = obj.stringValue("asset_name")?.ifBlank { null },
                assetType = obj.stringValue("asset_type")?.ifBlank { null },
                rarity = rarity,
                clickConsume = clickConsume,
                leftNextTimeMs = obj.longValue("left_next_time")?.takeIf { it > 0L },
                rightNextTimeMs = obj.longValue("right_next_time")?.takeIf { it > 0L },
            ),
        )
    }

    private fun JsonObject.intValue(key: String): Int? {
        val primitive = this[key] as? JsonPrimitive ?: return null
        return primitive.intOrNull ?: primitive.contentOrNull?.trim()?.toIntOrNull()
    }

    private fun JsonObject.longValue(key: String): Long? {
        val primitive = this[key] as? JsonPrimitive ?: return null
        return primitive.longOrNull ?: primitive.contentOrNull?.trim()?.toLongOrNull()
    }

    private fun JsonObject.stringValue(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull?.trim()

    private fun parseFailure(message: String): ApiError =
        ApiError(kind = ApiErrorKind.PARSE, detail = message)

    companion object {
        const val PATH_OPEN_CHEST = "/api/frontend/chests/open"
    }
}
