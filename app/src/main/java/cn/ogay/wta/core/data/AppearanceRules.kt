package cn.ogay.wta.core.data

import cn.ogay.wta.core.model.AppearanceSelection
import cn.ogay.wta.core.model.CatalogIndex
import cn.ogay.wta.core.network.ApiError
import cn.ogay.wta.core.network.ApiResult

/**
 * Pure appearance rules shared by the repositories and unit tests.
 *
 * Emotes are only compatible with a character when the emote has no role
 * (`roleId == 0`) or its role equals the character's role. If the target
 * character has no usable role mapping the safe fallback is an empty emote
 * list, never the previous character's emote list (which caused 20017).
 */
object AppearanceRules {
    const val MAX_EMOTES = 5

    fun filterEmotesForCharacter(
        emoteIds: List<Int>,
        targetCharacterId: Int,
        index: CatalogIndex,
    ): List<Int> {
        val character = index.character(targetCharacterId) ?: return emptyList()
        if (character.roleId <= 0) return emptyList()
        return emoteIds.asSequence()
            .mapNotNull { id ->
                val emote = index.emote(id) ?: return@mapNotNull null
                emote.assetId.takeIf { emote.roleId == 0 || emote.roleId == character.roleId }
            }
            .distinct()
            .take(MAX_EMOTES)
            .toList()
    }

    /** Reject a full rack before filtering, so an add never silently evicts another emote. */
    fun addEmote(
        currentEmoteIds: List<Int>,
        emoteId: Int,
        characterId: Int,
        index: CatalogIndex,
    ): List<Int>? {
        if (emoteId !in currentEmoteIds && currentEmoteIds.size >= MAX_EMOTES) return null
        if (!isEmoteCompatible(emoteId, characterId, index)) return null
        return filterEmotesForCharacter(currentEmoteIds + emoteId, characterId, index)
    }

    fun isEmoteCompatible(emoteId: Int, characterId: Int, index: CatalogIndex): Boolean {
        val character = index.character(characterId) ?: return false
        if (character.roleId <= 0) return false
        val emote = index.emote(emoteId) ?: return false
        return emote.roleId == 0 || emote.roleId == character.roleId
    }

    /**
     * Validates and canonicalizes a request. Positive emote ids are kept,
     * duplicates are removed, and more than five emotes are rejected rather
     * than silently sent to the server.
     */
    fun prepare(
        characterAssetId: Int,
        accessoryAssetId: Int,
        emoteAssetIds: List<Int>,
    ): ApiResult<AppearanceSelection> {
        if (characterAssetId <= 0) {
            return ApiResult.Failure(ApiError.validation("请先选择角色"))
        }
        if (accessoryAssetId < 0) {
            return ApiResult.Failure(ApiError.validation("配件数据无效"))
        }
        if (emoteAssetIds.any { it <= 0 }) {
            return ApiResult.Failure(ApiError.validation("表情数据无效，请重新同步"))
        }
        val distinct = emoteAssetIds.distinct()
        if (distinct.size > MAX_EMOTES) {
            return ApiResult.Failure(ApiError.validation("最多使用 $MAX_EMOTES 个表情"))
        }
        return ApiResult.Success(
            AppearanceSelection(
                characterAssetId = characterAssetId,
                accessoryAssetId = accessoryAssetId,
                emoteAssetIds = distinct,
            ),
        )
    }
}
