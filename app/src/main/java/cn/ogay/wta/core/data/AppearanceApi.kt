package cn.ogay.wta.core.data

import cn.ogay.wta.core.model.AppearanceSelection
import cn.ogay.wta.core.model.UserProfile
import cn.ogay.wta.core.network.ApiResult

/** Updates the server-side appearance and returns the refreshed full profile. */
interface AppearanceApi {
    suspend fun update(selection: AppearanceSelection): ApiResult<UserProfile>
}
