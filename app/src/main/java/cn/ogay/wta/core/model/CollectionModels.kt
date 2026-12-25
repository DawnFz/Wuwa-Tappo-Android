package cn.ogay.wta.core.model

/**
 * A row from POST /api/frontend/bags/list. The server keeps `is_collect` as an
 * int flag (1 means favorite); the field names mirror the wire format.
 */
data class BagAsset(
    val assetId: Int,
    val assetType: String = "",
    val assetName: String = "",
    val assetCode: String = "",
    val quantity: Int = 0,
    val rarity: String = "",
    val isCollect: Int = 0,
    val roleId: String = "",
    val seriesName: String = "",
    val starLevel: Int = 0,
) {
    val type: AssetType?
        get() = AssetType.fromApiName(assetType)

    val favorite: Boolean
        get() = isCollect == 1

    val rarityValue: Rarity
        get() = Rarity.fromApi(rarity)

    val roleIdValue: Int
        get() = roleId.toIntOrNull() ?: 0
}

data class PresetEmote(
    val assetId: Int,
    val assetName: String = "",
    val x: Int = 0,
    val y: Int = 0,
    val myX: Int = 0,
    val myY: Int = 0,
)

/**
 * A server preset as returned by GET /api/frontend/presets. Offset fields are
 * preserved alongside the catalog data used by the current UI.
 */
data class PresetEntry(
    val presetId: Int,
    val characterAssetId: Int,
    val characterAssetName: String = "",
    val characterOffsetX: Int = 0,
    val characterOffsetY: Int = 0,
    val characterMyOffsetX: Int = 0,
    val characterMyOffsetY: Int = 0,
    val accessoryAssetId: Int = 0,
    val accessoryAssetName: String = "",
    val accessoryOffsetX: Int = 0,
    val accessoryOffsetY: Int = 0,
    val accessoryMyOffsetX: Int = 0,
    val accessoryMyOffsetY: Int = 0,
    val emotes: List<PresetEmote> = emptyList(),
) {
    val emoteAssetIds: List<Int>
        get() = emotes.map { it.assetId }
}

/** Result of a synthesis call; the server returns at least a positive asset id. */
data class SynthesisResult(
    val assetId: Int,
    val quantity: Int? = null,
    val assetName: String? = null,
    val assetType: String? = null,
    val rarity: String? = null,
)

data class AppearanceSelection(
    val characterAssetId: Int,
    val accessoryAssetId: Int,
    val emoteAssetIds: List<Int>,
)
