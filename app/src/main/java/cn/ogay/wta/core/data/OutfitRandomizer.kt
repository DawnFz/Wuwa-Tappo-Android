package cn.ogay.wta.core.data

import cn.ogay.wta.core.model.AppearanceSelection
import cn.ogay.wta.core.model.AssetType
import cn.ogay.wta.core.model.BagAsset
import cn.ogay.wta.core.model.CatalogIndex
import cn.ogay.wta.core.model.OutfitMode
import cn.ogay.wta.core.network.getOrNull
import kotlin.random.Random

/**
 * Picks a random outfit from the owned bag rows. Only characters/accessories
 * that resolve through the catalog are candidates, and emotes go through the
 * same roleId compatibility filter used by normal character switching.
 */
object OutfitRandomizer {
    /** Component-only rolls preserve everything else, subject to character compatibility. */
    fun pick(
        bags: List<BagAsset>,
        index: CatalogIndex,
        random: Random = Random.Default,
        source: AppearanceSelection? = null,
        mode: OutfitMode = OutfitMode.FULL,
        keepEmotes: Boolean = mode != OutfitMode.FULL,
    ): AppearanceSelection? {
        if (source == null && mode != OutfitMode.FULL) return null
        val full = mode == OutfitMode.FULL
        val characterId = if (mode == OutfitMode.ACCESSORY) {
            source?.characterAssetId?.takeIf { index.character(it) != null }
        } else {
            val candidates = owned(bags, index, AssetType.CHARACTER_SKIN).filter { id ->
                full || compatible(index, id, requireNotNull(source).accessoryAssetId)
            }
            choose(candidates, source?.characterAssetId, full, random)
        } ?: return null
        val accessoryId = if (mode == OutfitMode.CHARACTER) {
            source?.accessoryAssetId
        } else {
            val candidates = owned(bags, index, AssetType.ACCESSORY).filter { compatible(index, characterId, it) }
            choose(if (full) listOf(0) + candidates else candidates, source?.accessoryAssetId, full, random)
        } ?: return null
        val emoteIds = if (keepEmotes) {
            source?.emoteAssetIds.orEmpty()
        } else {
            owned(bags, index, AssetType.EMOTE).shuffled(random)
        }
        val emotes = AppearanceRules.filterEmotesForCharacter(emoteIds, characterId, index)
        if (mode == OutfitMode.ACCESSORY && emotes != source?.emoteAssetIds) return null
        return AppearanceRules.prepare(
            characterAssetId = characterId,
            accessoryAssetId = accessoryId,
            emoteAssetIds = emotes,
        ).getOrNull()
    }

    /** A full roll may keep a component if there are no alternatives. A single-slot roll cannot. */
    private fun choose(candidates: List<Int>, current: Int?, full: Boolean, random: Random): Int? {
        val others = candidates.filterNot { it == current }
        return (if (full && others.isEmpty()) candidates else others).randomOrNull(random)
    }

    /** No random operation uses another account's inventory or a failed or pending read. */
    fun ready(state: CollectionState, accountId: Long): Boolean =
        accountId > 0 && state.bagAccountId == accountId && state.bagsLoaded &&
            state.bagError == null && !state.refreshing && !state.inventoryPending

    /** Under the write lock, recheck the exact captured draw without rolling again. */
    fun canApply(
        source: AppearanceSelection,
        draw: AppearanceSelection,
        state: CollectionState,
        accountId: Long,
        index: CatalogIndex?,
    ): Boolean {
        if (!ready(state, accountId) || index == null || draw == source) return false
        val character = draw.characterAssetId
        if (index.character(character) == null || !compatible(index, character, draw.accessoryAssetId)) return false
        val owned = state.bags.filter { it.quantity > 0 }.mapTo(mutableSetOf()) { it.type to it.assetId }
        if (character != source.characterAssetId && (AssetType.CHARACTER_SKIN to character) !in owned) return false
        val part = draw.accessoryAssetId
        if (part != 0 && part != source.accessoryAssetId && (AssetType.ACCESSORY to part) !in owned) return false
        return draw.emoteAssetIds.all { it in source.emoteAssetIds || (AssetType.EMOTE to it) in owned } &&
            AppearanceRules.filterEmotesForCharacter(draw.emoteAssetIds, character, index) == draw.emoteAssetIds
    }

    /** Accept a generic piece or a known match; never infer accessory restrictions from a name. */
    private fun compatible(index: CatalogIndex, characterId: Int, accessoryId: Int): Boolean {
        if (accessoryId == 0) return true
        val role = index.accessory(accessoryId)?.roleId ?: return false
        return role == 0 || (role > 0 && role == index.character(characterId)?.roleId)
    }

    /** The bag can contain unowned placeholders, unknown assets or repeated rows. */
    private fun owned(bags: List<BagAsset>, index: CatalogIndex, type: AssetType): List<Int> =
        bags.asSequence().filter { it.quantity > 0 && it.type == type }
            .map { it.assetId }.filter { it > 0 && index.item(type, it) != null }.distinct().toList()
}
