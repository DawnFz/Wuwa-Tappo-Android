package cn.ogay.wta.core.model

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/** Wire body shared by appearance updates and preset create/update routes. */
fun AppearanceSelection.toRequestJson(includePresetId: Int? = null): JsonObject =
    buildJsonObject {
        if (includePresetId != null) put("preset_id", includePresetId)
        put("character_asset_id", characterAssetId)
        put("accessory_asset_id", accessoryAssetId)
        putJsonArray("emote_asset_ids") {
            emoteAssetIds.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) }
        }
    }
