package cn.ogay.wta.feature.atlas

import cn.ogay.wta.core.data.CollectionState
import cn.ogay.wta.core.model.AssetType
import cn.ogay.wta.core.model.BagAsset
import cn.ogay.wta.core.model.Catalog
import cn.ogay.wta.core.model.CatalogIndex
import cn.ogay.wta.core.model.CatalogItem
import cn.ogay.wta.core.model.Rarity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AtlasRowBuilderTest {
    @Test
    fun expandedGroupsKeepCardsWhenAnotherGroupIsCollapsed() {
        val rows = build(
            catalog = catalog(epicOwned = 70, uncommonUnowned = 10),
            bags = (1..70).map { ownedBag(it) },
            filters = AtlasFilterState(
                collapsedRarities = setOf(Rarity.EPIC),
                limit = 60,
            ),
        )

        val sections = rows.filterIsInstance<AtlasRow.Section>()
        assertEquals(listOf(Rarity.EPIC, Rarity.UNCOMMON), sections.map { it.rarity })
        assertTrue(sections[0].collapsed)
        assertEquals(70, sections[0].count)
        assertFalse(sections[1].collapsed)
        assertEquals(10, sections[1].count)

        val cards = rows.filterIsInstance<AtlasRow.Card>()
        assertEquals(10, cards.size)
        assertTrue(cards.all { it.model.rarity == Rarity.UNCOMMON })
        assertTrue(rows.none { it is AtlasRow.LoadMore })
    }

    /** A collapsed group never contributes to either side of a pagination counter. */
    @Test
    fun footerCountsOnlyExpandedCards() {
        val rows = build(
            catalog(70, 61), emptyList(),
            AtlasFilterState(collapsedRarities = setOf(Rarity.EPIC)),
        )
        assertEquals(AtlasRow.LoadMore(60, 61), rows.last())
    }

    /** All section headers remain reachable without a no-op loading action. */
    @Test
    fun foldingEverythingLeavesOnlyTheHeaderAndSections() {
        val rows = build(
            catalog(70, 10), emptyList(),
            AtlasFilterState(collapsedRarities = Rarity.entries.toSet()),
        )
        assertEquals(3, rows.size)
        assertTrue(rows.drop(1).all { it is AtlasRow.Section && it.collapsed })
    }

    /** Inventory rows without copies are not owned, even if they carry a stale star. */
    @Test
    fun positiveQuantitiesCountOnceAndZeroIsMissing() {
        val rows = build(
            catalog(3, 0),
            listOf(ownedBag(1).copy(quantity = 70), ownedBag(2).copy(quantity = 0, isCollect = 1)),
            AtlasFilterState(),
        )
        assertEquals(1, (rows.first() as AtlasRow.Header).model.ownedCount)
        val cards = rows.filterIsInstance<AtlasRow.Card>().map { it.model }
        assertEquals(listOf(1), cards.filter { it.owned }.map { it.assetId })
        assertTrue(cards.none { it.favorite })
    }

    @Test
    fun pagingLimitAppliesPerRarityGroup() {
        val rows = build(
            catalog = catalog(epicOwned = 70, uncommonUnowned = 10),
            bags = (1..70).map { ownedBag(it) },
            filters = AtlasFilterState(limit = 60),
        )

        val cards = rows.filterIsInstance<AtlasRow.Card>()
        assertEquals(70, cards.size)
        assertEquals(60, cards.count { it.model.rarity == Rarity.EPIC })
        assertEquals(10, cards.count { it.model.rarity == Rarity.UNCOMMON })
        assertEquals(70, rows.filterIsInstance<AtlasRow.LoadMore>().single().visibleCount)
    }

    @Test
    fun noLoadMoreWhenEveryGroupFitsThePerGroupLimit() {
        val rows = build(
            catalog = catalog(epicOwned = 70, uncommonUnowned = 10),
            bags = (1..70).map { ownedBag(it) },
            filters = AtlasFilterState(limit = 100),
        )

        assertEquals(80, rows.filterIsInstance<AtlasRow.Card>().size)
        assertTrue(rows.none { it is AtlasRow.LoadMore })
    }

    /** Filtering out owned cards does not change progress or consume the visible page budget. */
    @Test
    fun missingOnlyKeepsOriginalProgressAcrossFoldingAndPaging() {
        val catalog = catalog(6, 3)
        val bags = listOf(ownedBag(2), ownedBag(6), ownedBag(1001))
        val filters = AtlasFilterState(missingOnly = true, limit = 2, collapsedRarities = setOf(Rarity.UNCOMMON))
        val rows = build(catalog, bags, filters)
        val header = (rows.first() as AtlasRow.Header).model
        assertEquals(9, header.totalCount)
        assertEquals(3, header.ownedCount)
        assertEquals(6, header.filteredCount)
        val sections = rows.filterIsInstance<AtlasRow.Section>()
        assertEquals(listOf(2 to 6, 1 to 3), sections.map { it.ownedCount to it.count })
        assertEquals(listOf(1, 3), rows.filterIsInstance<AtlasRow.Card>().map { it.model.assetId })
        assertEquals(AtlasRow.LoadMore(2, 4), rows.last())
        val next = build(catalog, bags, filters.more())
        assertEquals(sections, next.filterIsInstance<AtlasRow.Section>())
        assertEquals(listOf(1, 3, 4, 5), next.filterIsInstance<AtlasRow.Card>().map { it.model.assetId })
        assertTrue(next.none { it is AtlasRow.LoadMore })
    }

    /** Every advertised page adds cards; progress survives all folding and missing-only combinations. */
    @Test
    fun everyFooterAddsCardsWithoutChangingProgress() {
        val catalog = catalog(125, 97)
        val bags = catalog.allItems.filter { it.assetId % 4 == 0 }.map { ownedBag(it.assetId) }
        for (mask in 0..7) {
            var query = AtlasFilterState(missingOnly = mask and 1 != 0)
            if (mask and 2 != 0) query = query.toggled(Rarity.EPIC)
            if (mask and 4 != 0) query = query.toggled(Rarity.UNCOMMON)
            repeat(3) {
                val rows = build(catalog, bags, query)
                val header = (rows.first() as AtlasRow.Header).model
                assertEquals(bags.size, header.ownedCount)
                assertEquals(catalog.allItems.size, header.totalCount)
                val cards = rows.filterIsInstance<AtlasRow.Card>()
                val expanded = catalog.allItems.count { item ->
                    item.rarity !in query.collapsedRarities && (!query.missingOnly || item.assetId % 4 != 0)
                }
                val footer = rows.filterIsInstance<AtlasRow.LoadMore>().singleOrNull()
                if (cards.size == expanded) {
                    assertEquals(null, footer)
                } else {
                    assertEquals(AtlasRow.LoadMore(cards.size, expanded), footer)
                    val next = build(catalog, bags, query.more())
                    assertTrue(next.filterIsInstance<AtlasRow.Card>().size > cards.size)
                }
                query = query.more()
            }
        }
    }

    /** A loaded empty list differs from no successful request. */
    private fun build(catalog: Catalog, bags: List<BagAsset>, filters: AtlasFilterState) =
        AtlasRowBuilder.build(CatalogIndex(catalog), CollectionState(bags, bagsLoaded = true), null, filters)

    private fun catalog(epicOwned: Int, uncommonUnowned: Int): Catalog {
        val epics = (1..epicOwned).map { id ->
            CatalogItem(
                assetId = id,
                type = AssetType.CHARACTER_SKIN,
                displayName = "史诗$id",
                rarity = Rarity.EPIC,
            )
        }
        val uncommons = (1..uncommonUnowned).map { index ->
            val id = 1000 + index
            CatalogItem(
                assetId = id,
                type = AssetType.CHARACTER_SKIN,
                displayName = "精良$index",
                rarity = Rarity.UNCOMMON,
            )
        }
        return Catalog(
            fetchedAtEpochMs = 1L,
            assetsHost = "https://example.invalid",
            characters = epics + uncommons,
        )
    }

    private fun ownedBag(assetId: Int) = BagAsset(
        assetId = assetId,
        assetType = AssetType.CHARACTER_SKIN.apiName,
        assetName = "史诗$assetId",
        quantity = 1,
        rarity = "epic",
        isCollect = 0,
    )
}
