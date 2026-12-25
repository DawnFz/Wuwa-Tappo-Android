package cn.ogay.wta.feature.bag

import cn.ogay.wta.core.data.CollectionState
import cn.ogay.wta.core.data.PresetRules
import cn.ogay.wta.core.model.AppearanceSlot
import cn.ogay.wta.core.model.AssetType
import cn.ogay.wta.core.model.BagAsset
import cn.ogay.wta.core.model.Catalog
import cn.ogay.wta.core.model.CatalogIndex
import cn.ogay.wta.core.model.CatalogItem
import cn.ogay.wta.core.model.PresetEmote
import cn.ogay.wta.core.model.PresetEntry
import cn.ogay.wta.core.model.Rarity
import cn.ogay.wta.core.model.UserProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The bag uses the server order and one catalog index for both filtering and wearing. */
class BagRowBuilderTest {
    private val profile = UserProfile(
        id = 7, character = AppearanceSlot(1), accessory = AppearanceSlot(5),
        emote = listOf(AppearanceSlot(11), AppearanceSlot(12)),
    )
    private val index = CatalogIndex(
        Catalog(
            fetchedAtEpochMs = 1L, assetsHost = "",
            characters = listOf(
                CatalogItem(1, AssetType.CHARACTER_SKIN, "甲", roleId = 40, seriesCode = "a", rarity = Rarity.RARE),
                CatalogItem(2, AssetType.CHARACTER_SKIN, "乙", roleId = 50),
                CatalogItem(3, AssetType.CHARACTER_SKIN, "甲 · 新衣", roleId = 40, seriesCode = "b"),
            ),
            accessories = listOf(CatalogItem(5, AssetType.ACCESSORY, "发饰")),
            emotes = listOf(
                CatalogItem(11, AssetType.EMOTE, "专属", roleId = 40),
                CatalogItem(12, AssetType.EMOTE, "通用"),
                CatalogItem(13, AssetType.EMOTE, "其他", roleId = 50),
            ),
        ),
    )
    private val saved = PresetEntry(16, 1, accessoryAssetId = 5, emotes = listOf(PresetEmote(11), PresetEmote(12)))
    private val state = CollectionState(
        bags = listOf(2, 3, 1, 5, 11, 13, 12).map { BagAsset(it, quantity = 1) } +
            BagAsset(14, "emote", quantity = 1, seriesName = "联动", rarity = "epic"),
        presets = listOf(saved), bagsLoaded = true, presetsLoaded = true, newAssetIds = setOf(12),
    )

    /** Five plates minimum, at least one add button below ten, no eleventh entry. */
    @Test
    fun dynamicSlotsKeepExistingPresetsAndCapOnlyThePresentation() {
        for ((count, expected) in mapOf(0 to 5, 4 to 5, 5 to 6, 6 to 7, 9 to 10, 10 to 10, 11 to 10)) {
            val presets = (1..count).map { saved.copy(presetId = it) }
            val header = header(BagQuery(), state.copy(presets = presets))
            assertEquals(expected, header.slotCount)
            assertEquals(presets.take(10), header.presets)
            assertEquals(count < 10, header.canCreatePreset)
            assertEquals(count, presets.size)
        }
        assertFalse(header(BagQuery(), state.copy(presetsLoaded = false)).canCreatePreset)
    }

    /** Exact appearance includes the order, while the pinned selection uses the stable id. */
    @Test
    fun modifiedAndDeletedPresetsDoNotMasqueradeAsExactMatches() {
        assertEquals(16, header(BagQuery()).selectedPresetId)
        val reordered = state.copy(presets = listOf(saved.copy(emotes = saved.emotes.reversed())))
        assertNull(header(BagQuery(), reordered).selectedPresetId)
        val modified = header(BagQuery(), reordered, 16)
        assertTrue(modified.modified)
        assertEquals(16, modified.selectedPresetId)
        assertNull(header(BagQuery(), state.copy(presets = emptyList()), 16).selectedPresetId)
        assertFalse(header(BagQuery(), state, 16).modified)
    }

    /** Only unsaved incompatible emotes warrant a warning; skins of the same role retain them. */
    @Test
    fun warningUsesTheTargetRoleAndSavedOutfitNotJustTheCharacterId() {
        assertTrue(PresetRules.needsConfirmation(profile, 2, index, emptyList()))
        assertFalse(PresetRules.needsConfirmation(profile, 2, index, listOf(saved)))
        assertFalse(PresetRules.needsConfirmation(profile, 3, index, emptyList()))
        assertFalse(PresetRules.needsConfirmation(profile, 1, null, emptyList()))
        assertFalse(PresetRules.needsConfirmation(profile.copy(emote = listOf(AppearanceSlot(12))), 2, index, emptyList()))
        assertTrue(PresetRules.needsConfirmation(profile, 99, index, emptyList()))
        assertTrue(PresetRules.needsConfirmation(profile, 2, null, emptyList()))
    }

    /** Unknown assets cannot be treated as universal just because their role is absent. */
    @Test
    fun availableIncludesCommonButExclusiveDoesNotAndTracksRoleChanges() {
        val available = BagQuery(BagCategory.EMOTE, scope = EmoteScope.AVAILABLE)
        assertEquals(listOf(11, 12), ids(available))
        assertEquals(listOf(11), ids(available.copy(scope = EmoteScope.EXCLUSIVE)))
        assertEquals(listOf(13, 12), ids(available, profile.copy(character = AppearanceSlot(2))))
        assertTrue(ids(available, profile.copy(character = null)).isEmpty())
        assertEquals(listOf(13), ids(BagQuery(BagCategory.EMOTE, roleId = 50)))
        assertEquals(listOf(14), ids(BagQuery(BagCategory.EMOTE, seriesCode = "联动", rarity = Rarity.EPIC)))
    }

    /** Category filters intersect before pagination and never leak to a different tab. */
    @Test
    fun filtersUseAvailableMetadataAndResetOnTabChange() {
        val query = BagQuery(BagCategory.CHARACTER, roleId = 40, seriesCode = "a", rarity = Rarity.RARE, limit = 1)
        assertEquals(listOf(1), ids(query))
        assertEquals(listOf(40, 50), header(query).options.roles.map { it.first })
        val accessory = query.forCategory(BagCategory.ACCESSORY)
        assertEquals(BagQuery(BagCategory.ACCESSORY), accessory)
        assertTrue(header(accessory).options.roles.isEmpty())
        assertTrue(header(accessory).options.series.isEmpty())
        assertEquals(listOf(5), ids(accessory))
        assertEquals(state.bags.map { it.assetId }, ids(query.forCategory(BagCategory.RECENT)))
    }

    /** A previous collection snapshot may still be queued while a signed-in screen resets. */
    @Test
    fun previousAccountCannotLeakPresetOrUnreadStateAndRecentStillPages() {
        val query = BagQuery(limit = 2)
        val previous = state.copy(bagAccountId = 9)
        val hidden = header(query, previous)
        assertEquals(0, hidden.unreadCount)
        assertTrue(hidden.presets.isEmpty())
        assertEquals(0, hidden.filteredCount)
        val rows = BagRowBuilder.build(profile, index, state.copy(bagAccountId = 7), query)
        assertEquals(BagRow.LoadMore(2, state.bags.size), rows.last())
        assertEquals(listOf(2, 3), rows.filterIsInstance<BagRow.Card>().map { it.model.assetId })
    }

    /** An independent favorite toggle composes with the compatible-emote filter. */
    @Test
    fun favoritesCanNarrowCurrentRoleWithoutChangingTheInventory() {
        val snapshot = state.copy(bags = state.bags.map {
            it.copy(isCollect = if (it.assetId in setOf(12, 13)) 1 else 0)
        })
        val query = BagQuery(BagCategory.EMOTE, scope = EmoteScope.AVAILABLE, favoritesOnly = true)
        val rows = BagRowBuilder.build(profile, index, snapshot, query)
        assertEquals(listOf(12), rows.filterIsInstance<BagRow.Card>().map { it.model.assetId })
        assertEquals(2, snapshot.bags.count { it.favorite })
    }

    /** Slot navigation exposes the target without dropping the page footer or marking other cards. */
    @Test
    fun deepSlotLinkShowsTheTargetBeyondTheFirstPage() {
        val bags = (1..60).map { BagAsset(it + 100, "emote", quantity = 1) }
        val query = BagQuery(BagCategory.EMOTE, locateId = 130)
        val rows = BagRowBuilder.build(profile, index, state.copy(bags = bags, newAssetIds = setOf(130)), query)
        val cards = rows.filterIsInstance<BagRow.Card>()
        assertEquals(130, cards.single { it.model.isNew }.model.assetId)
        assertEquals(48, cards.size)
        assertEquals(BagRow.LoadMore(48, 60), rows.last())
        assertEquals(60, BagRowBuilder.build(profile, index, state.copy(bags = bags), query.more(48))
            .filterIsInstance<BagRow.Card>().size)
    }

    /** Select the visible header for assertions on slot state and available choices. */
    private fun header(query: BagQuery, snapshot: CollectionState = state, selected: Int? = null) =
        (BagRowBuilder.build(profile, index, snapshot, query, selected).first() as BagRow.Header).model

    /** Preserve bag order in comparisons, not just membership. */
    private fun ids(query: BagQuery, current: UserProfile = profile) =
        BagRowBuilder.build(current, index, state, query).filterIsInstance<BagRow.Card>().map { it.model.assetId }
}
