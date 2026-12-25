package cn.ogay.wta.core.network

import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull

fun <T> ApiResult<JsonElement?>.decodeJson(
    json: Json,
    serializer: KSerializer<T>,
): ApiResult<T> = when (this) {
    is ApiResult.Failure -> ApiResult.Failure(error)
    is ApiResult.Success -> {
        val element = value
        if (element == null || element is JsonNull) {
            ApiResult.Failure(
                ApiError(
                    kind = ApiErrorKind.PARSE,
                    detail = "服务器响应缺少数据",
                ),
            )
        } else {
            try {
                ApiResult.Success(json.decodeFromJsonElement(serializer, element))
            } catch (error: Exception) {
                ApiResult.Failure(
                    ApiError(
                        kind = ApiErrorKind.PARSE,
                        detail = "服务器响应格式无法解析",
                    ),
                )
            }
        }
    }
}

fun <T> ApiResult<T>.mapSuccess(transform: (T) -> Unit): ApiResult<Unit> = when (this) {
    is ApiResult.Failure -> ApiResult.Failure(error)
    is ApiResult.Success -> {
        transform(value)
        ApiResult.Success(Unit)
    }
}
