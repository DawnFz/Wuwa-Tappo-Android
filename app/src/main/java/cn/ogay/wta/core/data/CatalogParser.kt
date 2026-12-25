package cn.ogay.wta.core.data

import cn.ogay.wta.core.model.AssetType
import cn.ogay.wta.core.model.Artwork
import cn.ogay.wta.core.model.Catalog
import cn.ogay.wta.core.model.CatalogItem
import cn.ogay.wta.core.model.Rarity
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

/**
 * Converts the appearance asset JSON, the atlas list and the Chinese name
 * dictionary into the app's [Catalog]. Role ids come from the base asset
 * (`game_role_id`), never from `/api/common/atlas`.
 */
class CatalogParser {
    fun parse(
        assetsHost: String,
        appearance: JsonObject,
        dictionary: JsonObject,
        atlas: JsonArray,
        fetchedAtEpochMs: Long,
    ): Catalog {
        val host = assetsHost.trimEnd('/')
        val atlasMeta = parseAtlasMeta(atlas)
        val characters = parseType(
            baseKey = "character_skin",
            atlasKey = "character_skin_atlas",
            type = AssetType.CHARACTER_SKIN,
            host = host,
            appearance = appearance,
            dictionary = dictionary,
            atlasMeta = atlasMeta,
        )
        val accessories = parseType(
            baseKey = "accessory",
            atlasKey = "accessory_atlas",
            type = AssetType.ACCESSORY,
            host = host,
            appearance = appearance,
            dictionary = dictionary,
            atlasMeta = atlasMeta,
        )
        val emotes = parseType(
            baseKey = "emote",
            atlasKey = "emote_atlas",
            type = AssetType.EMOTE,
            host = host,
            appearance = appearance,
            dictionary = dictionary,
            atlasMeta = atlasMeta,
        )
        require(characters.isNotEmpty() || accessories.isNotEmpty() || emotes.isNotEmpty()) {
            "目录数据为空"
        }
        return Catalog(
            fetchedAtEpochMs = fetchedAtEpochMs,
            assetsHost = host,
            characters = characters,
            accessories = accessories,
            emotes = emotes,
        )
    }

    private fun parseType(
        baseKey: String,
        atlasKey: String,
        type: AssetType,
        host: String,
        appearance: JsonObject,
        dictionary: JsonObject,
        atlasMeta: Map<Int, AtlasMeta>,
    ): List<CatalogItem> {
        val baseEntries = appearance[baseKey] as? JsonObject ?: return emptyList()
        val atlasEntries = appearance[atlasKey] as? JsonObject
        val linksByBaseId = mutableMapOf<Int, AtlasLink>()
        atlasEntries?.forEach { (key, value) ->
            val atlasId = key.toIntOrNull() ?: return@forEach
            val entry = value as? JsonObject ?: return@forEach
            val baseId = entry.intField("height_light_id") ?: return@forEach
            linksByBaseId[baseId] = AtlasLink(
                atlasId = atlasId,
                artwork = entry.toArtwork(host),
            )
        }

        return baseEntries.mapNotNull { (key, value) ->
            val assetId = key.toIntOrNull() ?: return@mapNotNull null
            val entry = value as? JsonObject ?: return@mapNotNull null
            val link = linksByBaseId[assetId]
            val meta = link?.let { atlasMeta[it.atlasId] }
            val fileName = meta?.fileName
            val rawRoleId = entry.intField("game_role_id")
            val roleId = rawRoleId ?: roleIdFromFileName(fileName) ?: 0
            val seriesCode = if (type == AssetType.CHARACTER_SKIN) {
                seriesCodeFromFileName(fileName)
            } else {
                null
            }
            val seriesName = seriesCode?.let { dictionary.stringInSection("series", it) }
            CatalogItem(
                assetId = assetId,
                type = type,
                displayName = displayName(
                    type = type,
                    fileName = fileName,
                    dictionary = dictionary,
                    fallback = assetId.toString(),
                ),
                fileName = fileName,
                assetCode = meta?.assetCode,
                roleId = roleId,
                rarity = meta?.rarity ?: Rarity.UNKNOWN,
                image = entry.toArtwork(host),
                layers = if (type == AssetType.CHARACTER_SKIN) entry.characterLayers(host) else emptyMap(),
                thumbnail = link?.artwork,
                seriesCode = seriesCode,
                seriesName = seriesName,
            )
        }.sortedBy { it.assetId }
    }

    private fun parseAtlasMeta(atlas: JsonArray): Map<Int, AtlasMeta> {
        val result = mutableMapOf<Int, AtlasMeta>()
        for (element in atlas) {
            val entry = element as? JsonObject ?: continue
            val id = entry.intField("asset_id") ?: continue
            result[id] = AtlasMeta(
                fileName = entry.stringField("asset_name"),
                assetCode = entry.stringField("asset_code"),
                rarity = Rarity.fromApi(entry.stringField("rarity")),
            )
        }
        return result
    }

    private fun displayName(
        type: AssetType,
        fileName: String?,
        dictionary: JsonObject,
        fallback: String,
    ): String {
        if (fileName == null) return fallback
        val section = when (type) {
            AssetType.CHARACTER_SKIN -> "character"
            AssetType.ACCESSORY -> "accessory"
            AssetType.EMOTE -> "emote"
        }
        val basename = fileName.removeSuffix(".png")
        dictionary.stringInSection(section, fileName)?.let { return it }
        dictionary.stringInSection(section, basename)?.let { return it }

        val parts = basename.split('_')
        val labels = when (type) {
            AssetType.CHARACTER_SKIN -> if (parts.size >= 3) {
                listOf(
                    dictionary.stringInSection("character", parts[1]),
                    dictionary.stringInSection("series", parts[2]),
                )
            } else {
                emptyList()
            }

            AssetType.ACCESSORY -> if (parts.size >= 2) {
                listOf(dictionary.stringInSection("accessory", parts[1]))
            } else {
                emptyList()
            }

            AssetType.EMOTE -> if (parts.size >= 3) {
                listOf(
                    dictionary.stringInSection("character", parts[1]),
                    dictionary.stringInSection("emote", parts[2]),
                )
            } else {
                emptyList()
            }
        }.filterNotNull().filter { it.isNotBlank() }
        return labels.joinToString(" · ").ifBlank { fileName }
    }

    private fun roleIdFromFileName(fileName: String?): Int? {
        if (fileName == null) return null
        return ROLE_PATTERN.find(fileName)?.groupValues?.getOrNull(1)?.toIntOrNull()
    }

    private fun seriesCodeFromFileName(fileName: String?): String? {
        if (fileName == null) return null
        val parts = fileName.removeSuffix(".png").split('_')
        return parts.getOrNull(2)?.takeIf { it.isNotBlank() }
    }

    private fun JsonObject.toArtwork(host: String): Artwork? {
        val rawUrl = stringField("url") ?: return null
        return Artwork(
            url = resolveUrl(host, rawUrl),
            offsetX = intField("offset_x") ?: 0,
            offsetY = intField("offset_y") ?: 0,
            myOffsetX = intField("my_offset_x") ?: 0,
            myOffsetY = intField("my_offset_y") ?: 0,
        )
    }

    private fun JsonObject.characterLayers(host: String): Map<String, Artwork> {
        val layers = linkedMapOf<String, Artwork>()
        for (key in CHARACTER_LAYER_KEYS) {
            val layer = this[key] as? JsonObject ?: continue
            val artwork = layer.toArtwork(host) ?: continue
            layers[key] = artwork
        }
        return layers
    }

    private fun JsonObject.intField(key: String): Int? =
        (this[key] as? JsonPrimitive)?.intOrNull

    private fun JsonObject.stringField(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

    private fun JsonObject.stringInSection(section: String, key: String): String? {
        val sectionObject = this[section] as? JsonObject ?: return null
        return (sectionObject[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
    }

    private fun resolveUrl(host: String, raw: String): String {
        if (raw.startsWith("https://") || raw.startsWith("http://")) return raw
        return host.trimEnd('/') + "/" + raw.trimStart('/')
    }

    private data class AtlasLink(
        val atlasId: Int,
        val artwork: Artwork?,
    )

    private data class AtlasMeta(
        val fileName: String?,
        val assetCode: String?,
        val rarity: Rarity,
    )

    private companion object {
        const val ROLE_PATTERN_TEXT = "^(?:role|emote)_(\\d+)_"
        val ROLE_PATTERN = Regex(ROLE_PATTERN_TEXT)
        val CHARACTER_LAYER_KEYS = listOf("body1", "body2", "body3", "head1", "head2")
    }
}
