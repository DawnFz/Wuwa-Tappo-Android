package cn.ogay.wta.core.data

import cn.ogay.wta.core.model.AppearanceSelection
import cn.ogay.wta.core.model.BagAsset
import cn.ogay.wta.core.model.PresetEmote
import cn.ogay.wta.core.model.PresetEntry
import cn.ogay.wta.core.model.Rarity
import cn.ogay.wta.core.model.SynthesisResult
import cn.ogay.wta.core.model.toRequestJson
import cn.ogay.wta.core.network.ApiClient
import cn.ogay.wta.core.network.ApiError
import cn.ogay.wta.core.network.ApiErrorKind
import cn.ogay.wta.core.network.ApiResult
import cn.ogay.wta.core.network.RequestAuth
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/**
 * Kuro implementation of [CollectionApi]. Parsing is deliberately tolerant of
 * numeric ids delivered as strings and of unknown response fields: the service
 * mixes both styles across routes.
 */
class KuroCollectionApi(
    private val apiClient: ApiClient,
) : CollectionApi {
    override suspend fun listBags(): ApiResult<List<BagAsset>> =
        when (val result = apiClient.post(PATH_BAGS, EMPTY_BODY, RequestAuth.Session, retryable = true)) {
            is ApiResult.Failure -> result
            is ApiResult.Success -> parseBags(result.value)
        }

    override suspend fun listPresets(): ApiResult<List<PresetEntry>> =
        when (val result = apiClient.get(PATH_PRESETS, RequestAuth.Session, retryable = true)) {
            is ApiResult.Failure -> result
            is ApiResult.Success -> parsePresets(result.value)
        }

    override suspend fun setFavorite(assetId: Int, favorite: Boolean): ApiResult<Unit> {
        val body = buildJsonObject { put("asset_id", assetId) }
        val path = if (favorite) PATH_FAVORITE else PATH_UNFAVORITE
        return apiClient.post(path, body, RequestAuth.Session).toUnit()
    }

    override suspend fun createPreset(selection: AppearanceSelection): ApiResult<Int?> =
        when (
            val result = apiClient.post(
                PATH_PRESETS,
                selection.toRequestJson(),
                RequestAuth.Session,
            )
        ) {
            is ApiResult.Failure -> result
            is ApiResult.Success -> {
                val data = result.value as? JsonObject
                ApiResult.Success(data?.intValue("preset_id") ?: data?.intValue("id"))
            }
        }

    override suspend fun updatePreset(presetId: Int, selection: AppearanceSelection): ApiResult<Unit> {
        val body = selection.toRequestJson(includePresetId = presetId)
        return apiClient.put(PATH_PRESETS, body, RequestAuth.Session).toUnit()
    }

    override suspend fun deletePreset(presetId: Int): ApiResult<Unit> {
        val body = buildJsonObject { put("preset_id", presetId) }
        return apiClient.delete(PATH_PRESETS, body, RequestAuth.Session).toUnit()
    }

    override suspend fun synthesize(assetIds: List<Int>, sameLevel: Boolean): ApiResult<SynthesisResult> {
        val path = if (sameLevel) PATH_SYNTHESIS_SAME else PATH_SYNTHESIS
        val body = buildJsonObject {
            putJsonArray("asset_ids") { assetIds.forEach { add(JsonPrimitive(it)) } }
        }
        return when (val result = apiClient.post(path, body, RequestAuth.Session)) {
            is ApiResult.Failure -> result
            is ApiResult.Success -> parseSynthesis(result.value)
        }
    }

    override suspend fun redeem(code: String): ApiResult<Unit> {
        val body = buildJsonObject { put("code", code) }
        return apiClient.post(PATH_REDEEM, body, RequestAuth.Session).toUnit()
    }

    private fun parseBags(data: JsonElement?): ApiResult<List<BagAsset>> {
        val array = data as? JsonArray
            ?: return ApiResult.Failure(parseFailure("背包数据格式无效"))
        val bags = array.mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            val assetId = obj.intValue("asset_id") ?: return@mapNotNull null
            if (assetId <= 0) return@mapNotNull null
            BagAsset(
                assetId = assetId,
                assetType = obj.stringValue("asset_type"),
                assetName = obj.stringValue("asset_name"),
                assetCode = obj.stringValue("asset_code"),
                quantity = obj.intValue("quantity") ?: 0,
                rarity = obj.stringValue("rarity"),
                isCollect = obj.flagValue("is_collect"),
                roleId = obj.stringValue("role_id"),
                seriesName = obj.stringValue("series_name"),
                starLevel = obj.intValue("star_level") ?: 0,
            )
        }
        return ApiResult.Success(bags)
    }

    private fun parsePresets(data: JsonElement?): ApiResult<List<PresetEntry>> {
        val array = data as? JsonArray
            ?: return ApiResult.Failure(parseFailure("预设数据格式无效"))
        val presets = array.mapIndexedNotNull { position, element ->
            val obj = element as? JsonObject ?: return@mapIndexedNotNull null
            val characterId = obj.intValue("character_asset_id") ?: return@mapIndexedNotNull null
            if (characterId <= 0) return@mapIndexedNotNull null
            val presetId = obj.intValue("preset_id") ?: obj.intValue("id") ?: (position + 1)
            val emoteArray = obj["emotes"] as? JsonArray ?: JsonArray(emptyList())
            val emotes = emoteArray.mapNotNull(::parsePresetEmote).take(5)
            PresetEntry(
                presetId = presetId,
                characterAssetId = characterId,
                characterAssetName = obj.stringValue("character_asset_name"),
                characterOffsetX = obj.intValue("character_offset_x") ?: 0,
                characterOffsetY = obj.intValue("character_offset_y") ?: 0,
                characterMyOffsetX = obj.intValue("character_my_offset_x") ?: 0,
                characterMyOffsetY = obj.intValue("character_my_offset_y") ?: 0,
                accessoryAssetId = obj.intValue("accessory_asset_id") ?: 0,
                accessoryAssetName = obj.stringValue("accessory_asset_name"),
                accessoryOffsetX = obj.intValue("accessory_offset_x") ?: 0,
                accessoryOffsetY = obj.intValue("accessory_offset_y") ?: 0,
                accessoryMyOffsetX = obj.intValue("accessory_my_offset_x") ?: 0,
                accessoryMyOffsetY = obj.intValue("accessory_my_offset_y") ?: 0,
                emotes = emotes,
            )
        }
        return ApiResult.Success(presets)
    }

    private fun parsePresetEmote(element: JsonElement): PresetEmote? {
        if (element is JsonPrimitive) {
            val id = element.asInt() ?: return null
            return id.takeIf { it > 0 }?.let { PresetEmote(assetId = it) }
        }
        val obj = element as? JsonObject ?: return null
        val id = obj.intValue("asset_id") ?: obj.intValue("id") ?: return null
        if (id <= 0) return null
        return PresetEmote(
            assetId = id,
            assetName = obj.stringValue("asset_name"),
            x = obj.intValue("x") ?: 0,
            y = obj.intValue("y") ?: 0,
            myX = obj.intValue("my_x") ?: 0,
            myY = obj.intValue("my_y") ?: 0,
        )
    }

    private fun parseSynthesis(data: JsonElement?): ApiResult<SynthesisResult> {
        val obj = data as? JsonObject
            ?: return ApiResult.Failure(parseFailure("合成结果格式无效"))
        val assetId = obj.intValue("asset_id") ?: 0
        if (assetId <= 0) {
            return ApiResult.Failure(parseFailure("合成结果格式无效，请刷新背包核对"))
        }
        return ApiResult.Success(
            SynthesisResult(
                assetId = assetId,
                quantity = obj.intValue("quantity"),
                assetName = obj.stringValue("asset_name").takeIf { it.isNotBlank() },
                assetType = obj.stringValue("asset_type").takeIf { it.isNotBlank() },
                rarity = obj.synthesisRarity(),
            ),
        )
    }

    /** Accept a known textual PC label as a fallback; never guess an ordinal from a numeric code. */
    private fun JsonObject.synthesisRarity(): String? {
        val primary = stringValue("rarity").ifBlank { null }
        if (Rarity.fromApi(primary) != Rarity.UNKNOWN) return primary
        return stringValue("rarity_type").takeIf { Rarity.fromApi(it) != Rarity.UNKNOWN } ?: primary
    }

    private fun ApiResult<JsonElement?>.toUnit(): ApiResult<Unit> = when (this) {
        is ApiResult.Failure -> this
        is ApiResult.Success -> ApiResult.Success(Unit)
    }

    private fun JsonObject.intValue(key: String): Int? =
        (this[key] as? JsonPrimitive)?.asInt()

    private fun JsonPrimitive.asInt(): Int? =
        intOrNull ?: contentOrNull?.trim()?.toIntOrNull()

    private fun JsonObject.stringValue(key: String): String =
        (this[key] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()

    /**
     * Handles the int flag used by the live API and the boolean variant seen in
     * older fixtures.
     */
    private fun JsonObject.flagValue(key: String): Int {
        val primitive = this[key] as? JsonPrimitive ?: return 0
        primitive.booleanOrNull?.let { return if (it) 1 else 0 }
        return primitive.asInt() ?: 0
    }

    private fun parseFailure(message: String): ApiError =
        ApiError(kind = ApiErrorKind.PARSE, detail = message)

    companion object {
        private val EMPTY_BODY = buildJsonObject { }

        const val PATH_BAGS = "/api/frontend/bags/list"
        const val PATH_PRESETS = "/api/frontend/presets"
        const val PATH_FAVORITE = "/api/frontend/assets/favorites"
        const val PATH_UNFAVORITE = "/api/frontend/assets/favorites/cancel"
        const val PATH_SYNTHESIS = "/api/frontend/assets/synthesis"
        const val PATH_SYNTHESIS_SAME = "/api/frontend/assets/synthesis/same-level"
        const val PATH_REDEEM = "/api/frontend/redeems/use"
    }
}
