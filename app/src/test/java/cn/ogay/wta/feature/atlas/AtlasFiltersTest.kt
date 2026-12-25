package cn.ogay.wta.feature.atlas

import cn.ogay.wta.core.data.CollectionState
import cn.ogay.wta.core.model.AssetType
import cn.ogay.wta.core.model.BagAsset
import cn.ogay.wta.core.model.Catalog
import cn.ogay.wta.core.model.CatalogIndex
import cn.ogay.wta.core.model.CatalogItem
import cn.ogay.wta.core.model.Rarity
import cn.ogay.wta.core.model.UserProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The same catalog can be browsed by different users, with or without a current inventory. */
class AtlasFiltersTest {
    private val character = CatalogItem(1, AssetType.CHARACTER_SKIN, "甲", roleId = 10, seriesCode = "S", rarity = Rarity.RARE)
    private val catalog = Catalog(
        fetchedAtEpochMs = 1, assetsHost = "https://example.invalid",
        characters = listOf(
            character,
            character.copy(assetId = 2, displayName = "乙", roleId = 20, seriesCode = "T", rarity = Rarity.COMMON),
        ),
        accessories = listOf(CatalogItem(3, AssetType.ACCESSORY, "配件", rarity = Rarity.UNKNOWN)),
        emotes = listOf(CatalogItem(4, AssetType.EMOTE, "表情", roleId = 20, rarity = Rarity.COMMON)),
    )
    private val profile = UserProfile(id = 2, nickname = "user", playerId = "2")
    private val owned = BagAsset(1, "character_skin", quantity = 3)
    private val loaded = CollectionState(bags = listOf(owned), bagsLoaded = true, bagAccountId = 2)

    /** Supply an account-aware snapshot instead of assuming an unloaded bag is empty. */
    private fun rows(filters: AtlasFilterState, state: CollectionState = loaded, source: Catalog = catalog) =
        AtlasRowBuilder.build(CatalogIndex(source), state, profile, filters)

    /** A kind is a typed asset, not a quantity, catalog row or untyped id. */
    @Test
    fun countsDistinctTypedAssetsAndResolvesSparseBags() {
        val mixed = catalog.copy(
            characters = catalog.characters + character,
            accessories = listOf(CatalogItem(1, AssetType.ACCESSORY, "配件", rarity = Rarity.RARE)),
            emotes = emptyList(),
        )
        val state = loaded.copy(bags = listOf(owned, owned, owned.copy(assetId = 2, assetType = "")))
        val rows = rows(AtlasFilterState(), state, mixed)
        val header = (rows.first() as AtlasRow.Header).model
        assertEquals(3, header.totalCount)
        assertEquals(2, header.ownedCount)
        val cards = rows.filterIsInstance<AtlasRow.Card>()
        assertEquals(3, cards.size)
        assertFalse(cards.single { it.model.type == AssetType.ACCESSORY }.model.owned)
    }

    /** Sparse id lookup must not assign inventory to the last type sharing an ambiguous id. */
    @Test
    fun ambiguousSparseRowsCannotGrantOwnership() {
        val source = catalog.copy(accessories = listOf(CatalogItem(1, AssetType.ACCESSORY, "配件")))
        val sparse = loaded.copy(bags = listOf(owned.copy(assetType = "")))
        val rows = rows(AtlasFilterState(), sparse, source)
        assertEquals(0, (rows.first() as AtlasRow.Header).model.ownedCount)
        assertTrue(rows.filterIsInstance<AtlasRow.Card>().none { it.model.owned })
    }

    /** Choices include metadata beyond the current filter, current page and owned inventory. */
    @Test
    fun categoryChoicesIgnorePaginationAndOtherFilters() {
        val filter = AtlasFilterState(AtlasCategory.CHARACTER, roleId = 10, seriesCode = "S", limit = 1)
        val header = (rows(filter).first() as AtlasRow.Header).model
        assertEquals(listOf(10, 20), header.options.roles.map { it.first })
        assertEquals(listOf("S", "T"), header.options.series.map { it.first })
        assertEquals(listOf(Rarity.COMMON, Rarity.RARE), header.options.rarities)
        assertEquals(1, header.totalCount)
        assertEquals(1, header.ownedCount)
        val other = rows(filter.forCategory(AtlasCategory.ACCESSORY))
        val options = (other.first() as AtlasRow.Header).model.options
        assertTrue(options.roles.isEmpty() && options.series.isEmpty())
        assertEquals(listOf(Rarity.UNKNOWN), options.rarities)
        assertEquals(3, (other.last() as AtlasRow.Card).model.assetId)
        val emote = rows(filter.forCategory(AtlasCategory.EMOTE))
        assertEquals(listOf(20 to "乙"), (emote.first() as AtlasRow.Header).model.options.roles)
    }

    /** Switching tabs cannot carry a now-hidden condition, folded set or expanded page. */
    @Test
    fun changingCategoriesResetsTheWholeQueryButReselectingDoesNot() {
        val old = AtlasFilterState(
            AtlasCategory.CHARACTER, 9, "series", Rarity.EPIC,
            collapsedRarities = setOf(Rarity.COMMON), limit = 180, missingOnly = true,
        )
        assertEquals(old, old.forCategory(AtlasCategory.CHARACTER))
        assertEquals(AtlasFilterState(AtlasCategory.ACCESSORY), old.forCategory(AtlasCategory.ACCESSORY))
        assertEquals(AtlasFilterState(AtlasCategory.CHARACTER), old.cleared())
        assertEquals(60, old.firstPage().limit)
        assertTrue(old.firstPage().collapsedRarities.isEmpty())
    }

    /** Completion requires a nonempty scope and an actual matching inventory. */
    @Test
    fun distinguishesCompleteEmptyAndUnknownInventory() {
        val filters = AtlasFilterState(missingOnly = true, rarity = Rarity.RARE)
        assertEquals(AtlasRow.Empty(complete = true), rows(filters).last())
        assertEquals(AtlasRow.Empty(complete = false), rows(filters.copy(rarity = Rarity.EPIC)).last())
        for (state in listOf(CollectionState(), loaded.copy(bagAccountId = 1))) {
            val unknown = rows(filters, state)
            assertEquals(null, (unknown.first() as AtlasRow.Header).model.ownedCount)
            assertEquals(null, unknown.filterIsInstance<AtlasRow.Section>().single().ownedCount)
            assertFalse((unknown.last() as AtlasRow.Card).model.owned)
        }
        val pending = rows(filters, loaded.copy(inventoryPending = true))
        assertTrue((pending.first() as AtlasRow.Header).model.bagNotice)
        assertEquals(AtlasRow.Empty(complete = false), pending.last())
    }
}
