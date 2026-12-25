package cn.ogay.wta.core.data

import cn.ogay.wta.core.model.Artwork
import cn.ogay.wta.core.model.AssetType
import cn.ogay.wta.core.model.BagAsset
import cn.ogay.wta.core.model.Catalog
import cn.ogay.wta.core.model.CatalogIndex
import cn.ogay.wta.core.model.CatalogItem
import cn.ogay.wta.core.model.Rarity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SynthesisRulesTest {
    private val index = CatalogIndex(
        Catalog(
            fetchedAtEpochMs = 1L,
            assetsHost = "https://cdn.example",
            emotes = listOf(
                item(1, Rarity.COMMON),
                item(2, Rarity.UNCOMMON),
                item(3, Rarity.RARE),
                item(4, Rarity.EPIC),
            ),
        ),
    )

    @Test
    fun sameLevelGroupNeedsFiveSpareCopies() {
        val enough = SynthesisRules.groups(
            bags = listOf(bag(id = 1, rarity = Rarity.COMMON, quantity = 6)),
            index = index,
            sameLevel = true,
        )
        assertEquals(1, enough.size)
        assertEquals(5, enough.single().spareCopies)

        val notEnough = SynthesisRules.groups(
            bags = listOf(bag(id = 1, rarity = Rarity.COMMON, quantity = 5)),
            index = index,
            sameLevel = true,
        )
        assertTrue(notEnough.isEmpty())
    }

    @Test
    fun upgradeGroupNeedsTenSpareCopiesAndRoomToUpgrade() {
        val common = SynthesisRules.groups(
            bags = listOf(bag(id = 1, rarity = Rarity.COMMON, quantity = 11)),
            index = index,
            sameLevel = false,
        )
        assertEquals(1, common.size)

        val max = SynthesisRules.groups(
            bags = listOf(bag(id = 4, rarity = Rarity.EPIC, quantity = 11)),
            index = index,
            sameLevel = false,
        )
        assertTrue(max.isEmpty())

        val rare = SynthesisRules.groups(
            bags = listOf(bag(id = 3, rarity = Rarity.RARE, quantity = 11)),
            index = index,
            sameLevel = false,
        )
        assertEquals(1, rare.size)
    }

    @Test
    fun materialIdsPreferNonFavoriteSparesAndKeepOneCopy() {
        val group = SynthesisRules.groups(
            bags = listOf(
                bag(id = 2, rarity = Rarity.COMMON, quantity = 3, favorite = 1),
                bag(id = 1, rarity = Rarity.COMMON, quantity = 4, favorite = 0),
            ),
            index = index,
            sameLevel = true,
        ).single()

        val ids = SynthesisRules.materialIds(group, sameLevel = true)

        assertEquals(listOf(1, 1, 1, 2, 2), ids)
    }

    /** Subtract hand-picked copies before filling any empty slots from the same group. */
    @Test
    fun oneClickRespectsManualSelectionAndFavoritePriority() {
        val bags = listOf(
            bag(1, Rarity.COMMON, 6),
            bag(2, Rarity.UNCOMMON, 4),
            bag(5, Rarity.UNCOMMON, 4, favorite = 1),
        )
        assertEquals(List(5) { 1 }, SynthesisRules.autoSelect(bags, index, true, emptyList()))
        assertEquals(
            listOf(5, 2, 5, 2, 2),
            SynthesisRules.autoSelect(bags, index, true, listOf(5, 2, 5)),
        )
        assertTrue(SynthesisRules.autoSelect(bags.dropLast(1), index, true, listOf(2)).isEmpty())
        assertTrue(SynthesisRules.autoSelect(bags, index, true, listOf(5, 1)).isEmpty())
        assertTrue(SynthesisRules.autoSelect(bags, index, true, List(4) { 5 }).isEmpty())
    }

    /** Submission must agree with the picker's catalog fallbacks. */
    @Test
    fun validateResolvesSparseBagMetadataButRejectsUnknownGroups() {
        val sparse = bag(1, Rarity.UNKNOWN, 11).copy(assetType = "")
        assertNull(SynthesisRules.validate(List(10) { 1 }, listOf(sparse), false, index))
        val unresolved = bag(90, Rarity.UNKNOWN, 6)
        assertNotNull(SynthesisRules.validate(List(5) { 90 }, listOf(unresolved), true, index))
    }

    @Test
    fun validateRejectsWrongCountMixedRarityAndExcessCopies() {
        val bags = listOf(
            bag(id = 1, rarity = Rarity.COMMON, quantity = 4),
            bag(id = 2, rarity = Rarity.RARE, quantity = 3),
        )
        assertNotNull(SynthesisRules.validate(listOf(1, 1, 1, 1), bags, sameLevel = true))
        assertNotNull(
            SynthesisRules.validate(
                listOf(1, 1, 1, 2, 2),
                bags,
                sameLevel = true,
            ),
        )

        val commonBags = listOf(
            bag(id = 1, rarity = Rarity.COMMON, quantity = 4),
            bag(id = 2, rarity = Rarity.COMMON, quantity = 3),
        )
        assertNull(
            SynthesisRules.validate(
                listOf(1, 1, 1, 2, 2),
                commonBags,
                sameLevel = true,
            ),
        )
        assertNotNull(
            SynthesisRules.validate(
                listOf(1, 1, 1, 1, 2),
                commonBags,
                sameLevel = true,
            ),
        )
    }

    @Test
    fun validateChecksUpgradeRarityCeilingOnlyForUpgradeMode() {
        val epicBags = listOf(bag(id = 4, rarity = Rarity.EPIC, quantity = 11))
        assertNotNull(
            SynthesisRules.validate(List(10) { 4 }, epicBags, sameLevel = false, index = index),
        )
        assertNull(
            SynthesisRules.validate(List(5) { 4 }, epicBags, sameLevel = true, index = index),
        )

        val rareBags = listOf(bag(id = 3, rarity = Rarity.RARE, quantity = 11))
        assertNull(
            SynthesisRules.validate(List(10) { 3 }, rareBags, sameLevel = false, index = index),
        )
    }

    /** The optional exclusion must apply to both manual and automatic selection. */
    @Test
    fun protectingStarsExcludesTheirCopiesWithoutSwitchingTheChosenGroup() {
        val starred = bag(5, Rarity.UNCOMMON, 6, favorite = 1)
        val bags = listOf(bag(1, Rarity.COMMON, 6), bag(2, Rarity.UNCOMMON, 4), starred)
        assertTrue(SynthesisRules.isEligible(starred, index, true))
        assertTrue(!SynthesisRules.isEligible(starred, index, true, protectFavorites = true))
        assertEquals(List(5) { 1 }, SynthesisRules.autoSelect(bags, index, true, emptyList(), protectFavorites = true))
        assertTrue(SynthesisRules.autoSelect(bags, index, true, listOf(2), protectFavorites = true).isEmpty())
        assertTrue(SynthesisRules.autoSelect(bags, index, true, listOf(5), protectFavorites = true).isEmpty())
        assertEquals(listOf(2, 2, 2, 5, 5), SynthesisRules.autoSelect(bags, index, true, listOf(2)))
        assertNotNull(SynthesisRules.validate(List(5) { 5 }, bags, true, index, protectFavorites = true))
    }

    /** Rebuilds keep the valid prefix order and discard only unusable, excess or mixed copies. */
    @Test
    fun draftIsReconciledAgainstNewInventoryAndProtection() {
        val bags = listOf(bag(1, Rarity.COMMON, 3), bag(2, Rarity.COMMON, 2, 1), bag(3, Rarity.RARE, 11))
        val draft = SynthesisDraft(SynthesisMode.SAME_LEVEL, selected = listOf(90, 1, 2, 3, 1, 1, 2))
        assertEquals(listOf(1, 2, 1), SynthesisRules.reconcile(draft, bags, index).selected)
        val protected = draft.copy(protectFavorites = true)
        assertEquals(listOf(1, 1), SynthesisRules.reconcile(protected, bags, index).selected)
        assertTrue(SynthesisRules.reconcile(draft, emptyList(), index).selected.isEmpty())
        assertEquals(listOf(90, 1, 2, 3, 1, 1, 2), draft.selected)
    }

    /** The copy ceiling and upgrade restriction also apply on rotation and inventory reload. */
    @Test
    fun restoredDraftObservesModeLimitAndTierCeiling() {
        val bags = listOf(bag(4, Rarity.EPIC, 12))
        val draft = SynthesisDraft(selected = List(10) { 4 })
        assertTrue(SynthesisRules.reconcile(draft, bags, index).selected.isEmpty())
        val same = draft.copy(mode = SynthesisMode.SAME_LEVEL)
        assertEquals(List(5) { 4 }, SynthesisRules.reconcile(same, bags, index).selected)
    }

    private fun bag(
        id: Int,
        rarity: Rarity,
        quantity: Int,
        favorite: Int = 0,
    ): BagAsset = BagAsset(
        assetId = id,
        assetType = AssetType.EMOTE.apiName,
        assetName = "表情$id",
        quantity = quantity,
        rarity = rarity.apiName(),
        isCollect = favorite,
    )

    private fun item(id: Int, rarity: Rarity): CatalogItem = CatalogItem(
        assetId = id,
        type = AssetType.EMOTE,
        displayName = "表情$id",
        rarity = rarity,
        image = Artwork(url = "https://cdn.example/$id.png"),
    )

    private fun Rarity.apiName(): String = when (this) {
        Rarity.COMMON -> "common"
        Rarity.UNCOMMON -> "uncommon"
        Rarity.RARE -> "rare"
        Rarity.EPIC -> "epic"
        Rarity.UNKNOWN -> ""
    }
}
