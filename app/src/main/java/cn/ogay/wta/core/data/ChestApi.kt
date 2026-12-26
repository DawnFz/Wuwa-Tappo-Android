package cn.ogay.wta.core.data

import cn.ogay.wta.core.model.ChestOpenResult
import cn.ogay.wta.core.model.ChestPlace
import cn.ogay.wta.core.network.ApiResult

/** Authenticated chest opening endpoint; separate from [CollectionApi] to preserve existing fakes. */
interface ChestApi {
    suspend fun openChest(place: ChestPlace, clickNum: Long): ApiResult<ChestOpenResult>
}
