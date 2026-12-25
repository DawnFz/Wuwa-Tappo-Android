package cn.ogay.wta.core.data

import cn.ogay.wta.core.model.Rarity
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class CatalogParserTest {
    private val parser = CatalogParser()

    @Test
    fun parsesAssetsAtlasDictionaryAndRoleIds() {
        val catalog = parser.parse(
            assetsHost = "https://cdn.example/",
            appearance = json.parseToJsonElement(APPEARANCE).jsonObject,
            dictionary = json.parseToJsonElement(DICTIONARY).jsonObject,
            atlas = json.parseToJsonElement(ATLAS).jsonArray,
            fetchedAtEpochMs = 123456L,
        )

        assertEquals(2, catalog.characters.size)
        val character = catalog.characters.first { it.assetId == 2 }
        assertEquals("角色甲 · 系列一", character.displayName)
        assertEquals(1407, character.roleId)
        assertEquals("1004", character.assetCode)
        assertEquals("1004", character.seriesCode)
        assertEquals("系列一", character.seriesName)
        assertEquals(Rarity.COMMON, character.rarity)
        assertEquals("https://cdn.example/character/char.png?v=1", character.image?.url)
        assertEquals(1, character.image?.offsetX)
        assertEquals(2, character.image?.offsetY)
        assertEquals(-3, character.image?.myOffsetX)
        assertEquals("https://cdn.example/character_atlas/char.png", character.thumbnail?.url)
        assertEquals(
            setOf("body1", "body2", "body3", "head1", "head2"),
            character.layers.keys,
        )
        assertEquals("https://cdn.example/character/body1.png", character.layers["body1"]?.url)

        val fallbackCharacter = catalog.characters.first { it.assetId == 3 }
        assertEquals(1407, fallbackCharacter.roleId)
        assertEquals("角色甲 · 系列二", fallbackCharacter.displayName)

        val accessory = catalog.accessories.single()
        assertEquals("配件甲", accessory.displayName)
        assertEquals(0, accessory.roleId)
        assertEquals(Rarity.UNCOMMON, accessory.rarity)
        assertEquals(9, accessory.image?.offsetX)

        val emote = catalog.emotes.first { it.assetId == 1615 }
        assertEquals("角色乙 · 威胁", emote.displayName)
        assertEquals(1606, emote.roleId)
        assertEquals(Rarity.RARE, emote.rarity)

        val universalEmote = catalog.emotes.first { it.assetId == 1616 }
        assertEquals(0, universalEmote.roleId)
        assertEquals("角色乙 · 威胁", universalEmote.displayName)
        assertEquals(Rarity.EPIC, universalEmote.rarity)
        assertEquals("role_1407_1004.png", character.fileName)
    }

    @Test
    fun rejectsAnEmptyCatalog() {
        assertThrows(IllegalArgumentException::class.java) {
            parser.parse(
                assetsHost = "https://cdn.example",
                appearance = json.parseToJsonElement("{}").jsonObject,
                dictionary = json.parseToJsonElement("{}").jsonObject,
                atlas = json.parseToJsonElement("[]").jsonArray,
                fetchedAtEpochMs = 1L,
            )
        }
    }

    @Test
    fun rarityParsingIsCaseInsensitiveAndSafe() {
        assertEquals(Rarity.COMMON, Rarity.fromApi("Common"))
        assertEquals(Rarity.UNCOMMON, Rarity.fromApi("uncommon"))
        assertEquals(Rarity.RARE, Rarity.fromApi("Rare"))
        assertEquals(Rarity.EPIC, Rarity.fromApi("EPIC"))
        assertEquals(Rarity.UNKNOWN, Rarity.fromApi("mystery"))
        assertEquals(Rarity.UNKNOWN, Rarity.fromApi(null))
    }

    private companion object {
        val json = Json

        val APPEARANCE = """
            {
              "character_skin": {
                "2": {
                  "game_role_id": 1407,
                  "url": "character/char.png?v=1",
                  "offset_x": 1, "offset_y": 2, "my_offset_x": -3, "my_offset_y": -4,
                  "body1": {"url": "character/body1.png", "offset_x": 5},
                  "body2": {"url": "character/body2.png"},
                  "body3": {"url": "character/body3.png"},
                  "head1": {"url": "character/head1.png"},
                  "head2": {"url": "character/head2.png"}
                },
                "3": {
                  "url": "character/char2.png"
                }
              },
              "character_skin_atlas": {
                "1267": {"height_light_id": 2, "game_role_id": 0, "url": "character_atlas/char.png"},
                "1268": {"height_light_id": 3, "game_role_id": 0, "url": "character_atlas/char2.png"}
              },
              "accessory": {
                "1345": {"game_role_id": 0, "url": "accessory/a.png", "offset_x": 9}
              },
              "accessory_atlas": {
                "1402": {"height_light_id": 1345, "game_role_id": 0, "url": "accessory_atlas/a.png"}
              },
              "emote": {
                "1615": {"game_role_id": 1606, "url": "emote/e.png"},
                "1616": {"game_role_id": 0, "url": "emote/u.png"}
              },
              "emote_atlas": {
                "1780": {"height_light_id": 1615, "game_role_id": 0, "url": "emote_atlas/e.png"},
                "1781": {"height_light_id": 1616, "game_role_id": 0, "url": "emote_atlas/u.png"}
              }
            }
        """.trimIndent()

        val DICTIONARY = """
            {
              "character": {"1407": "角色甲", "1606": "角色乙"},
              "series": {"1004": "系列一", "1005": "系列二"},
              "accessory": {"1104": "配件甲"},
              "emote": {"threaten": "威胁"}
            }
        """.trimIndent()

        val ATLAS = """
            [
              {"asset_id":1267,"asset_name":"role_1407_1004.png","asset_code":"1004","asset_type":"character_skin_atlas","rarity":"common"},
              {"asset_id":1268,"asset_name":"role_1407_1005.png","asset_code":"1005","asset_type":"character_skin_atlas","rarity":"common"},
              {"asset_id":1402,"asset_name":"accessory_1104.png","asset_code":"1104","asset_type":"accessory_atlas","rarity":"Uncommon"},
              {"asset_id":1780,"asset_name":"emote_1606_threaten.png","asset_code":"1606","asset_type":"emote_atlas","rarity":"rare"},
              {"asset_id":1781,"asset_name":"emote_1606_threaten.png","asset_code":"1606","asset_type":"emote_atlas","rarity":"Epic"}
            ]
        """.trimIndent()
    }
}
