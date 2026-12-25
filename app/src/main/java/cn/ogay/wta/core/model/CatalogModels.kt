package cn.ogay.wta.core.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
enum class AssetType(val apiName: String) {
    CHARACTER_SKIN("character_skin"),
    ACCESSORY("accessory"),
    EMOTE("emote");

    companion object {
        fun fromApiName(value: String?): AssetType? {
            val normalized = value?.trim()?.lowercase()?.removeSuffix("_atlas") ?: return null
            return entries.firstOrNull { it.apiName == normalized }
        }
    }
}

@Serializable
enum class Rarity {
    COMMON,
    UNCOMMON,
    RARE,
    EPIC,
    UNKNOWN;

    companion object {
        fun fromApi(value: String?): Rarity = when (value?.trim()?.lowercase()) {
            "common" -> COMMON
            "uncommon" -> UNCOMMON
            "rare" -> RARE
            "epic" -> EPIC
            else -> UNKNOWN
        }
    }
}

@Serializable
data class Artwork(
    val url: String,
    @SerialName("offset_x") val offsetX: Int = 0,
    @SerialName("offset_y") val offsetY: Int = 0,
    @SerialName("my_offset_x") val myOffsetX: Int = 0,
    @SerialName("my_offset_y") val myOffsetY: Int = 0,
)

@Serializable
data class CatalogItem(
    val assetId: Int,
    val type: AssetType,
    val displayName: String,
    val fileName: String? = null,
    val assetCode: String? = null,
    val roleId: Int = 0,
    val rarity: Rarity = Rarity.UNKNOWN,
    val image: Artwork? = null,
    val layers: Map<String, Artwork> = emptyMap(),
    val thumbnail: Artwork? = null,
    val seriesCode: String? = null,
    val seriesName: String? = null,
)

@Serializable
data class Catalog(
    val schemaVersion: Int = CURRENT_SCHEMA_VERSION,
    val fetchedAtEpochMs: Long,
    val assetsHost: String,
    val characters: List<CatalogItem> = emptyList(),
    val accessories: List<CatalogItem> = emptyList(),
    val emotes: List<CatalogItem> = emptyList(),
) {
    /** A derived, non-serialized index per immutable snapshot. Publication warms it off the UI thread. */
    val index: CatalogIndex by lazy { CatalogIndex(this) }

    val allItems: List<CatalogItem>
        get() = characters + accessories + emotes

    companion object {
        const val CURRENT_SCHEMA_VERSION = 1
    }
}
