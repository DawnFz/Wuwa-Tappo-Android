package cn.ogay.wta.core.data

import cn.ogay.wta.core.model.Artwork
import cn.ogay.wta.core.model.AssetType
import cn.ogay.wta.core.model.Catalog
import cn.ogay.wta.core.model.CatalogIndex
import cn.ogay.wta.core.model.CatalogItem
import cn.ogay.wta.core.network.ApiErrorKind
import cn.ogay.wta.core.network.ApiResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppearanceRulesTest {
    private val index = CatalogIndex(
        Catalog(
            fetchedAtEpochMs = 1L,
            assetsHost = "https://cdn.example",
            characters = listOf(
                item(1, AssetType.CHARACTER_SKIN, "角色甲", roleId = 10),
                item(2, AssetType.CHARACTER_SKIN, "角色乙", roleId = 20),
                item(3, AssetType.CHARACTER_SKIN, "无映射角色", roleId = 0),
            ),
            accessories = listOf(item(100, AssetType.ACCESSORY, "配件", roleId = 0)),
            emotes = listOf(
                item(200, AssetType.EMOTE, "通用表情", roleId = 0),
                item(201, AssetType.EMOTE, "甲表情一", roleId = 10),
                item(202, AssetType.EMOTE, "乙表情", roleId = 20),
                item(203, AssetType.EMOTE, "甲表情二", roleId = 10),
                item(204, AssetType.EMOTE, "甲表情三", roleId = 10),
                item(205, AssetType.EMOTE, "甲表情四", roleId = 10),
                item(206, AssetType.EMOTE, "甲表情五", roleId = 10),
            ),
        ),
    )

    @Test
    fun filterKeepsUniversalAndTargetRoleOnly() {
        val result = AppearanceRules.filterEmotesForCharacter(
            emoteIds = listOf(201, 200, 202, 201, 203),
            targetCharacterId = 1,
            index = index,
        )

        assertEquals(listOf(201, 200, 203), result)
    }

    @Test
    fun missingOrUnmappedCharacterClearsEmotes() {
        assertTrue(
            AppearanceRules.filterEmotesForCharacter(
                emoteIds = listOf(200, 201),
                targetCharacterId = 3,
                index = index,
            ).isEmpty(),
        )
        assertTrue(
            AppearanceRules.filterEmotesForCharacter(
                emoteIds = listOf(200, 201),
                targetCharacterId = 999,
                index = index,
            ).isEmpty(),
        )
    }

    @Test
    fun addEmoteRejectsOtherCharacterRole() {
        assertNull(
            AppearanceRules.addEmote(
                currentEmoteIds = listOf(200, 201),
                emoteId = 202,
                characterId = 1,
                index = index,
            ),
        )
    }

    /** Adding to a full set must never silently replace an existing emote. */
    @Test
    fun addEmoteRejectsSixthSlot() {
        val result = AppearanceRules.addEmote(
            currentEmoteIds = listOf(200, 201, 203, 204, 205),
            emoteId = 206,
            characterId = 1,
            index = index,
        )

        assertNull(result)
        assertEquals(
            listOf(200, 201, 203, 204, 206),
            AppearanceRules.addEmote(listOf(200, 201, 203, 204), 206, 1, index),
        )
    }

    @Test
    fun prepareDeduplicatesEmotesAndRejectsInvalidSelections() {
        val ok = AppearanceRules.prepare(1, 0, listOf(200, 201, 200))
        assertTrue(ok is ApiResult.Success)
        assertEquals(listOf(200, 201), (ok as ApiResult.Success).value.emoteAssetIds)

        val tooMany = AppearanceRules.prepare(1, 0, listOf(1, 2, 3, 4, 5, 6))
        assertEquals(ApiErrorKind.VALIDATION, (tooMany as ApiResult.Failure).error.kind)

        val badCharacter = AppearanceRules.prepare(0, 0, emptyList())
        assertEquals(ApiErrorKind.VALIDATION, (badCharacter as ApiResult.Failure).error.kind)

        val badEmote = AppearanceRules.prepare(1, 0, listOf(1, 0))
        assertEquals(ApiErrorKind.VALIDATION, (badEmote as ApiResult.Failure).error.kind)
    }

    private fun item(
        id: Int,
        type: AssetType,
        name: String,
        roleId: Int = 0,
    ): CatalogItem = CatalogItem(
        assetId = id,
        type = type,
        displayName = name,
        roleId = roleId,
        image = Artwork(url = "https://cdn.example/$id.png"),
    )
}
