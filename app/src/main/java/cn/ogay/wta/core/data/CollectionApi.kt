package cn.ogay.wta.core.data

import cn.ogay.wta.core.model.AppearanceSelection
import cn.ogay.wta.core.model.BagAsset
import cn.ogay.wta.core.model.PresetEntry
import cn.ogay.wta.core.model.SynthesisResult
import cn.ogay.wta.core.network.ApiResult

/**
 * Authenticated collection endpoints. Kept as an interface so repository tests
 * can exercise partial failures and local mutations without a real server.
 */
interface CollectionApi {
    suspend fun listBags(): ApiResult<List<BagAsset>>

    suspend fun listPresets(): ApiResult<List<PresetEntry>>

    suspend fun setFavorite(assetId: Int, favorite: Boolean): ApiResult<Unit>

    suspend fun createPreset(selection: AppearanceSelection): ApiResult<Int?>

    suspend fun updatePreset(presetId: Int, selection: AppearanceSelection): ApiResult<Unit>

    suspend fun deletePreset(presetId: Int): ApiResult<Unit>

    suspend fun synthesize(assetIds: List<Int>, sameLevel: Boolean): ApiResult<SynthesisResult>

    suspend fun redeem(code: String): ApiResult<Unit>
}
