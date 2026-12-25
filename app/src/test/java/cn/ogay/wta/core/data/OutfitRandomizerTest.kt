package cn.ogay.wta.core.data

import cn.ogay.wta.core.model.AppearanceSelection
import cn.ogay.wta.core.model.Artwork
import cn.ogay.wta.core.model.AssetType
import cn.ogay.wta.core.model.BagAsset
import cn.ogay.wta.core.model.Catalog
import cn.ogay.wta.core.model.CatalogIndex
import cn.ogay.wta.core.model.CatalogItem
import cn.ogay.wta.core.model.OutfitMode
import cn.ogay.wta.core.model.Rarity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class OutfitRandomizerTest {
    private val index = CatalogIndex(
        Catalog(
            fetchedAtEpochMs = 1L,
            assetsHost = "https://cdn.example",
            characters = listOf(
                item(1, AssetType.CHARACTER_SKIN, roleId = 10),
                item(2, AssetType.CHARACTER_SKIN, roleId = 20),
            ),
            accessories = listOf(item(100, AssetType.ACCESSORY, roleId = 0)),
            emotes = listOf(
                item(200, AssetType.EMOTE, roleId = 0),
                item(201, AssetType.EMOTE, roleId = 10),
                item(202, AssetType.EMOTE, roleId = 20),
                item(203, AssetType.EMOTE, roleId = 10),
            ),
        ),
    )

    @Test
    fun pickedEmotesAreCompatibleWithPickedCharacter() {
        val bags = listOf(
            bag(1, AssetType.CHARACTER_SKIN),
            bag(2, AssetType.CHARACTER_SKIN),
            bag(100, AssetType.ACCESSORY),
            bag(200, AssetType.EMOTE),
            bag(201, AssetType.EMOTE),
            bag(202, AssetType.EMOTE),
            bag(203, AssetType.EMOTE),
        )
        repeat(20) { seed ->
            val selection = OutfitRandomizer.pick(bags, index, Random(seed))!!
            assertTrue(selection.characterAssetId == 1 || selection.characterAssetId == 2)
            assertTrue(selection.accessoryAssetId == 0 || selection.accessoryAssetId == 100)
            assertEquals(selection.emoteAssetIds.distinct(), selection.emoteAssetIds)
            assertTrue(selection.emoteAssetIds.size <= AppearanceRules.MAX_EMOTES)
            val roleId = when (selection.characterAssetId) {
                1 -> 10
                2 -> 20
                else -> error("unexpected character")
            }
            selection.emoteAssetIds.forEach { emoteId ->
                val emote = index.emote(emoteId)!!
                assertTrue(emote.roleId == 0 || emote.roleId == roleId)
            }
        }
    }

    @Test
    fun unownedAndUnknownItemsAreExcluded() {
        val bags = listOf(
            bag(1, AssetType.CHARACTER_SKIN),
            bag(2, AssetType.CHARACTER_SKIN, quantity = 0),
            bag(999, AssetType.CHARACTER_SKIN),
            bag(100, AssetType.ACCESSORY, quantity = 0),
            bag(999, AssetType.ACCESSORY),
            bag(201, AssetType.EMOTE),
            bag(202, AssetType.EMOTE, quantity = 0),
        )

        repeat(20) { seed ->
            val selection = OutfitRandomizer.pick(bags, index, Random(seed))!!
            assertEquals(1, selection.characterAssetId)
            assertEquals(0, selection.accessoryAssetId)
            assertEquals(listOf(201), selection.emoteAssetIds)
        }
    }

    /** A future role-bound accessory must not be paired with a different character. */
    @Test
    fun excludesAccessoryForAnotherRole() {
        val restricted = CatalogIndex(index.catalog.copy(accessories = listOf(item(101, AssetType.ACCESSORY, 20))))
        val bags = listOf(bag(1, AssetType.CHARACTER_SKIN), bag(101, AssetType.ACCESSORY))
        repeat(20) { seed ->
            assertEquals(0, OutfitRandomizer.pick(bags, restricted, Random(seed))!!.accessoryAssetId)
        }
    }

    @Test
    fun noOwnedCharacterReturnsNull() {
        val bags = listOf(
            bag(100, AssetType.ACCESSORY),
            bag(201, AssetType.EMOTE),
        )

        assertNull(OutfitRandomizer.pick(bags, index, Random(0)))
    }

    @Test
    fun genericEmoteIsKeptForEitherCharacter() {
        val bags = listOf(
            bag(1, AssetType.CHARACTER_SKIN),
            bag(200, AssetType.EMOTE),
        )

        val selection = OutfitRandomizer.pick(bags, index, Random(0))!!
        assertEquals(listOf(200), selection.emoteAssetIds)
    }

    /** Accessory-only rolls cannot unequip a piece, reroll the character or shuffle emotes. */
    @Test
    fun accessoryOnlyChangesExactlyOneSlot() {
        val source = AppearanceSelection(1, 0, listOf(201, 200))
        val bags = listOf(bag(100, AssetType.ACCESSORY), bag(2, AssetType.CHARACTER_SKIN))
        val draw = OutfitRandomizer.pick(bags, index, source = source, mode = OutfitMode.ACCESSORY)
        assertEquals(source.copy(accessoryAssetId = 100), draw)
        assertNull(OutfitRandomizer.pick(bags, index, source = draw, mode = OutfitMode.ACCESSORY))
    }

    /** A single-component roll carries the current compatible rack instead of drawing a new one. */
    @Test
    fun characterOnlyRetainsAccessoryAndCompatibleEmotesInOrder() {
        val source = AppearanceSelection(1, 100, listOf(201, 200))
        val bags = listOf(bag(1, AssetType.CHARACTER_SKIN), bag(2, AssetType.CHARACTER_SKIN), bag(202, AssetType.EMOTE))
        val draw = OutfitRandomizer.pick(bags, index, source = source, mode = OutfitMode.CHARACTER)
        assertEquals(AppearanceSelection(2, 100, listOf(200)), draw)
        val bound = CatalogIndex(index.catalog.copy(accessories = listOf(item(100, AssetType.ACCESSORY, 10))))
        assertNull(OutfitRandomizer.pick(bags, bound, source = source, mode = OutfitMode.CHARACTER))
    }

    /** A preview can never create room interactions for emotes not actually equipped. */
    @Test
    fun localRotationKeepsOnlyCompatibleEquippedEmotes() {
        val source = AppearanceSelection(1, 0, listOf(201, 200))
        val bags = listOf(bag(2, AssetType.CHARACTER_SKIN), bag(202, AssetType.EMOTE))
        val draw = OutfitRandomizer.pick(bags, index, source = source, keepEmotes = true)
        assertEquals(listOf(200), draw!!.emoteAssetIds)
    }

    /** A pending, stale, or unowned inventory must not be used for a random draw. */
    @Test
    fun issuedDrawRequiresCurrentInventoryAndCatalog() {
        val source = AppearanceSelection(1, 0, listOf(201, 200))
        val draw = source.copy(accessoryAssetId = 100)
        val ready = CollectionState(bagsLoaded = true, bagAccountId = 7, bags = listOf(bag(100, AssetType.ACCESSORY)))
        assertTrue(OutfitRandomizer.canApply(source, draw, ready, 7, index))
        for (stale in listOf(ready.copy(inventoryPending = true), ready.copy(bagAccountId = 8),
            ready.copy(refreshing = true), ready.copy(bags = emptyList()), ready.copy(bagsLoaded = false))) {
            assertTrue(!OutfitRandomizer.canApply(source, draw, stale, 7, index))
        }
        assertTrue(!OutfitRandomizer.canApply(source, draw.copy(emoteAssetIds = listOf(202)), ready, 7, index))
    }

    private fun bag(
        id: Int,
        type: AssetType,
        quantity: Int = 1,
    ): BagAsset = BagAsset(
        assetId = id,
        assetType = type.apiName,
        assetName = "item-$id",
        quantity = quantity,
    )

    private fun item(id: Int, type: AssetType, roleId: Int): CatalogItem = CatalogItem(
        assetId = id,
        type = type,
        displayName = "item-$id",
        roleId = roleId,
        rarity = Rarity.RARE,
        image = Artwork(url = "https://cdn.example/$id.png"),
    )
}
