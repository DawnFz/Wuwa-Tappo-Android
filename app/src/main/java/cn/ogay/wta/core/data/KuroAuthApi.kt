package cn.ogay.wta.core.data

import cn.ogay.wta.core.model.UserProfile
import cn.ogay.wta.core.network.ApiError
import cn.ogay.wta.core.network.ApiErrorKind
import cn.ogay.wta.core.network.ApiResult
import cn.ogay.wta.core.network.ApiClient
import cn.ogay.wta.core.network.RequestAuth
import cn.ogay.wta.core.network.decodeJson
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/** Kuro API implementation of [AuthApi]. */
class KuroAuthApi(
    private val apiClient: ApiClient,
    private val json: Json,
) : AuthApi {
    override suspend fun requestUidCode(playerId: Long): ApiResult<Unit> {
        val body = buildJsonObject {
            put("playerId", playerId)
        }
        return when (val result = apiClient.post(PATH_UID_SEND_CODE, body, RequestAuth.None)) {
            is ApiResult.Success -> ApiResult.Success(Unit)
            is ApiResult.Failure -> result
        }
    }

    override suspend fun loginWithUid(playerId: Long, code: Int): ApiResult<IssuedToken> {
        val body = buildJsonObject {
            put("playerId", playerId)
            put("code", code)
        }
        return when (val result = apiClient.post(PATH_UID_LOGIN, body, RequestAuth.None)) {
            is ApiResult.Failure -> result
            is ApiResult.Success -> parseIssuedToken(result.value)
        }
    }

    override suspend fun fetchProfile(token: String): ApiResult<UserProfile> =
        apiClient.get(PATH_ME, RequestAuth.Token(token), retryable = true)
            .decodeJson(json, UserProfile.serializer())

    override suspend fun renewToken(token: String): ApiResult<Long?> {
        return when (val result = apiClient.get(PATH_RENEW, RequestAuth.Token(token), retryable = true)) {
            is ApiResult.Failure -> result
            is ApiResult.Success -> parseRenewal(result.value)
        }
    }

    private fun parseIssuedToken(data: JsonElement?): ApiResult<IssuedToken> {
        val obj = data as? JsonObject
            ?: return ApiResult.Failure(parseFailure("登录响应缺少数据"))
        val token = obj["token"]?.let { (it as? JsonPrimitive)?.contentOrNull }
            ?.takeIf { it.isNotBlank() }
            ?: return ApiResult.Failure(parseFailure("登录响应缺少 Token"))
        val expiry = expiryValue(obj)
        return ApiResult.Success(
            IssuedToken(
                token = token,
                expireAtMs = expiry?.let(TokenPolicy::expiryFromApi),
            ),
        )
    }

    private fun parseRenewal(data: JsonElement?): ApiResult<Long?> {
        return when (data) {
            is JsonObject -> {
                val expiry = expiryValue(data)
                if (expiry != null) {
                    ApiResult.Success(TokenPolicy.expiryFromApi(expiry))
                } else {
                    val confirmed = (data["success"] as? JsonPrimitive)?.booleanOrNull == true
                    if (confirmed) {
                        ApiResult.Success(null)
                    } else {
                        ApiResult.Failure(parseFailure("续期响应缺少有效期"))
                    }
                }
            }

            is JsonPrimitive -> {
                if (data.booleanOrNull == true) {
                    ApiResult.Success(null)
                } else {
                    ApiResult.Failure(parseFailure("续期响应格式无效"))
                }
            }

            else -> ApiResult.Failure(parseFailure("续期响应格式无效"))
        }
    }

    private fun expiryValue(obj: JsonObject): Long? {
        val millis = (obj["expire_at_ms"] as? JsonPrimitive)?.longOrNull
        if (millis != null) return millis
        return (obj["expire_time"] as? JsonPrimitive)?.longOrNull
    }

    private fun parseFailure(message: String): ApiError =
        ApiError(kind = ApiErrorKind.PARSE, detail = message)

    private companion object {
        const val PATH_UID_SEND_CODE = "/api/auth/uid-send-code"
        const val PATH_UID_LOGIN = "/api/auth/uid-login"
        const val PATH_ME = "/api/frontend/user/me"
        const val PATH_RENEW = "/api/frontend/user/renew-token"
    }
}
