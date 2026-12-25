package cn.ogay.wta.core.data

import cn.ogay.wta.core.model.AppearanceSelection
import cn.ogay.wta.core.model.CatalogIndex
import cn.ogay.wta.core.model.PresetEntry
import cn.ogay.wta.core.model.UserProfile

/** Compare only wearable IDs, preserving emote order and ignoring empty slots and artwork metadata. */
fun UserProfile.outfit() = AppearanceSelection(
    characterAssetId = character?.id ?: 0,
    accessoryAssetId = (accessory?.id ?: 0).coerceAtLeast(0),
    emoteAssetIds = emote.map { it.id }.filter { it > 0 },
)

/** Client-side presentation limits; the preset parser retains the entire server response. */
object PresetRules {
    const val LIMIT = 10
    private const val MIN_SLOTS = 5

    /** Keep a free save position until all ten are occupied. */
    fun slotCount(count: Int): Int = (count + 1).coerceIn(MIN_SLOTS, LIMIT)

    /** Empty accessory and absent accessory are the same outfit. */
    fun matches(preset: PresetEntry, outfit: AppearanceSelection): Boolean =
        preset.characterAssetId == outfit.characterAssetId &&
            preset.accessoryAssetId.coerceAtLeast(0) == outfit.accessoryAssetId &&
            preset.emoteAssetIds == outfit.emoteAssetIds

    /** Preserve the user's chosen slot when editing, even when another slot happens to match. */
    fun selected(presets: List<PresetEntry>, profile: UserProfile?, preferredId: Int?): PresetEntry? {
        val outfit = profile?.outfit() ?: return null
        return presets.firstOrNull { it.presetId == preferredId } ?: presets.firstOrNull { matches(it, outfit) }
    }

    /** Warn only when an unsaved outfit would lose a role-bound or unmapped emote on a character change. */
    fun needsConfirmation(
        profile: UserProfile,
        targetId: Int,
        index: CatalogIndex?,
        presets: List<PresetEntry>,
    ): Boolean {
        val current = profile.outfit()
        if (current.characterAssetId == targetId || current.emoteAssetIds.isEmpty()) return false
        if (presets.any { matches(it, current) }) return false
        return current.emoteAssetIds.any { id ->
            index == null || (index.emote(id)?.roleId != 0 && !AppearanceRules.isEmoteCompatible(id, targetId, index))
        }
    }
}
