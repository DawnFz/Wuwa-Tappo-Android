package cn.ogay.wta.core.data

import cn.ogay.wta.core.model.AppearanceSelection
import cn.ogay.wta.core.model.UserProfile
import cn.ogay.wta.core.model.toRequestJson
import cn.ogay.wta.core.network.ApiClient
import cn.ogay.wta.core.network.ApiResult
import cn.ogay.wta.core.network.RequestAuth
import cn.ogay.wta.core.network.decodeJson
import kotlinx.serialization.json.Json

/**
 * PUT /api/frontend/user/me/appearance. A successful call returns the complete
 * user object (verified on the live host), so the session profile can be
 * replaced without another /user/me request.
 */
class KuroAppearanceApi(
    private val apiClient: ApiClient,
    private val json: Json,
) : AppearanceApi {
    override suspend fun update(selection: AppearanceSelection): ApiResult<UserProfile> =
        apiClient.put(
            path = PATH_APPEARANCE,
            body = selection.toRequestJson(),
            auth = RequestAuth.Session,
            retryable = false,
        ).decodeJson(json, UserProfile.serializer())

    companion object {
        const val PATH_APPEARANCE = "/api/frontend/user/me/appearance"
    }
}
