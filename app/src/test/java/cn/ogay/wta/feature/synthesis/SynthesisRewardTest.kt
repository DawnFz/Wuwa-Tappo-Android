package cn.ogay.wta.feature.synthesis

import cn.ogay.wta.core.model.Artwork
import cn.ogay.wta.core.model.AssetType
import cn.ogay.wta.core.model.BagAsset
import cn.ogay.wta.core.model.Catalog
import cn.ogay.wta.core.model.CatalogIndex
import cn.ogay.wta.core.model.CatalogItem
import cn.ogay.wta.core.model.Rarity
import cn.ogay.wta.core.model.SynthesisResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The result tile and its motion use one resolved rarity, independent of image timing. */
class SynthesisRewardTest {
    private val index = CatalogIndex(
        Catalog(
            fetchedAtEpochMs = 1, assetsHost = "https://cdn.example",
            emotes = listOf(
                CatalogItem(1, AssetType.EMOTE, "目录", rarity = Rarity.EPIC,
                    thumbnail = Artwork("atlas"), image = Artwork("full")),
                CatalogItem(2, AssetType.EMOTE, "", image = Artwork("fallback")),
            ),
        ),
    )

    /** Recognized catalog metadata has priority over inconsistent fallback labels. */
    @Test
    fun prefersAtlasThumbnailNameAndKnownCatalogTier() {
        val reward = SynthesisResult(1, assetName = "响应", rarity = "rare").reward(index, emptyList())
        assertEquals("atlas", reward.imageUrl)
        assertEquals("目录", reward.name)
        assertEquals(Rarity.EPIC, reward.rarity)
    }

    /** Unknown catalog tiers must not suppress a recognized response tier. */
    @Test
    fun fallsBackToResponseAndFullImage() {
        val reward = SynthesisResult(2, assetName = "响应", rarity = "rare").reward(index, emptyList())
        assertEquals("fallback", reward.imageUrl)
        assertEquals("响应", reward.name)
        assertEquals(Rarity.RARE, reward.rarity)
    }

    /** An unresolved reward stays neutral until usable metadata arrives. */
    @Test
    fun acceptsMatchingBagFallbackOnly() {
        val result = SynthesisResult(3, assetType = "accessory")
        val bag = BagAsset(3, "accessory", "背包", quantity = 1, rarity = "uncommon")
        val reward = result.reward(index, listOf(bag))
        assertEquals(Rarity.UNCOMMON, reward.rarity)
        assertEquals("背包", reward.name)
        val unknown = result.reward(null, listOf(bag.copy(assetType = "emote")))
        assertEquals(Rarity.UNKNOWN, unknown.rarity)
        assertNull(unknown.name)
        assertNull(unknown.imageUrl)
    }
}
