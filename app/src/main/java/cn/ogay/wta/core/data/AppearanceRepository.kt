package cn.ogay.wta.core.data

import cn.ogay.wta.core.model.AppearanceSelection
import cn.ogay.wta.core.model.Catalog
import cn.ogay.wta.core.model.CatalogIndex
import cn.ogay.wta.core.model.PresetEntry
import cn.ogay.wta.core.model.UserProfile
import cn.ogay.wta.core.network.ApiError
import cn.ogay.wta.core.network.ApiResult
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Coordinates appearance writes. Profile reads happen inside the shared write
 * lock, emotes are filtered before switching characters, and successful PUT
 * responses replace the session profile without an extra /user/me request.
 */
class AppearanceRepository(
    private val api: AppearanceApi,
    private val sessionManager: SessionManager,
    private val catalogProvider: suspend () -> Catalog?,
    private val writeGate: WriteGate,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    suspend fun setCharacter(characterAssetId: Int): ApiResult<UserProfile> =
        mutate { profile, index ->
            val emotes = if (index == null) {
                emptyList()
            } else {
                AppearanceRules.filterEmotesForCharacter(
                    emoteIds = profile.outfit().emoteAssetIds,
                    targetCharacterId = characterAssetId,
                    index = index,
                )
            }
            AppearanceRules.prepare(
                characterAssetId = characterAssetId,
                accessoryAssetId = (profile.accessory?.id ?: 0).coerceAtLeast(0),
                emoteAssetIds = emotes,
            )
        }

    /** An old remove button cannot unequip an accessory chosen since that dialog was shown. */
    suspend fun setAccessory(accessoryAssetId: Int, expectedId: Int? = null): ApiResult<UserProfile> =
        mutate { profile, _ ->
            if (expectedId != null && profile.accessory?.id != expectedId) {
                return@mutate ApiResult.Failure(ApiError.validation("配件已变化，请重新选择"))
            }
            AppearanceRules.prepare(
                characterAssetId = profile.character?.id ?: 0,
                accessoryAssetId = accessoryAssetId,
                emoteAssetIds = profile.outfit().emoteAssetIds,
            )
        }

    /** Adds an emote when absent, otherwise removes it. */
    suspend fun toggleEmote(emoteId: Int, expectedEquipped: Boolean? = null): ApiResult<UserProfile> =
        mutate { profile, index ->
            if (index == null) {
                return@mutate ApiResult.Failure(ApiError.validation("目录尚未就绪，请稍后重试"))
            }
            val characterId = profile.character?.id ?: 0
            if (characterId <= 0) {
                return@mutate ApiResult.Failure(ApiError.validation("请先选择角色"))
            }
            val current = profile.outfit().emoteAssetIds
            val equipped = emoteId in current
            if (expectedEquipped != null && expectedEquipped != equipped) return@mutate staleRack()
            val next = if (equipped) {
                current.filterNot { it == emoteId }
            } else {
                AppearanceRules.addEmote(
                    currentEmoteIds = current,
                    emoteId = emoteId,
                    characterId = characterId,
                    index = index,
                ) ?: return@mutate ApiResult.Failure(
                    ApiError.validation(
                        if (current.size >= AppearanceRules.MAX_EMOTES) {
                            "已装备 ${AppearanceRules.MAX_EMOTES} 个表情，请先卸下一个"
                        } else {
                            "当前角色无法使用这个表情"
                        },
                    ),
                )
            }
            AppearanceRules.prepare(
                characterAssetId = characterId,
                accessoryAssetId = (profile.accessory?.id ?: 0).coerceAtLeast(0),
                emoteAssetIds = next,
            )
        }

    /** Resolve IDs under WriteGate, never apply the slot indices from an old preview. */
    suspend fun swapEmotes(firstId: Int, secondId: Int): ApiResult<UserProfile> = mutate { profile, _ ->
        val current = profile.outfit()
        val ids = current.emoteAssetIds.toMutableList()
        val first = ids.indexOf(firstId)
        val second = ids.indexOf(secondId)
        if (first < 0 || second < 0 || first == second || ids.distinct().size != ids.size) {
            return@mutate staleRack()
        }
        java.util.Collections.swap(ids, first, second)
        AppearanceRules.prepare(current.characterAssetId, current.accessoryAssetId, ids)
    }

    /** A stale gesture must not turn a remove into an add or silently change another slot. */
    private fun staleRack() = ApiResult.Failure(ApiError.validation("表情槽已变化，请重新操作"))

    suspend fun applyPreset(preset: PresetEntry): ApiResult<UserProfile> =
        mutate { _, index ->
            val emotes = if (index == null) {
                emptyList()
            } else {
                AppearanceRules.filterEmotesForCharacter(
                    emoteIds = preset.emoteAssetIds,
                    targetCharacterId = preset.characterAssetId,
                    index = index,
                )
            }
            AppearanceRules.prepare(
                characterAssetId = preset.characterAssetId,
                accessoryAssetId = preset.accessoryAssetId.coerceAtLeast(0),
                emoteAssetIds = emotes,
            )
        }

    /** Applies an already validated random outfit chosen from owned items. */
    suspend fun replaceOutfit(
        selection: AppearanceSelection,
        stillValid: (UserProfile, CatalogIndex?) -> Boolean = { _, _ -> true },
    ): ApiResult<UserProfile> = mutate { profile, index ->
        if (!stillValid(profile, index)) {
            return@mutate ApiResult.Failure(ApiError.validation("装扮或库存已变化，请重新选择"))
        }
        AppearanceRules.prepare(
            characterAssetId = selection.characterAssetId,
            accessoryAssetId = selection.accessoryAssetId,
            emoteAssetIds = selection.emoteAssetIds,
        )
    }

    /**
     * Runs one write while holding the shared lock. The builder reads the
     * current profile and optional catalog mapping, then returns either a
     * validated selection or a user-facing validation failure.
     */
    private suspend fun mutate(
        build: (UserProfile, CatalogIndex?) -> ApiResult<AppearanceSelection>,
    ): ApiResult<UserProfile> = withContext(ioDispatcher) {
        writeGate.exclusive {
            val profile = sessionManager.profile.value
                ?: return@exclusive ApiResult.Failure(ApiError.validation("尚未登录"))
            val index = catalogProvider()?.index
            val selection = when (val built = build(profile, index)) {
                is ApiResult.Failure -> return@exclusive built
                is ApiResult.Success -> built.value
            }
            when (val result = api.update(selection)) {
                is ApiResult.Failure -> {
                    if (result.error.isAuthFailure) sessionManager.invalidateCurrentSession()
                    result
                }

                is ApiResult.Success -> {
                    sessionManager.replaceProfileAfterWrite(result.value)
                    result
                }
            }
        }
    }
}
