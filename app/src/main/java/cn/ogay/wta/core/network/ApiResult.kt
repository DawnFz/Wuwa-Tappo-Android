package cn.ogay.wta.core.network

/**
 * Result of an API call. Failures always carry the structured server error so
 * that code, request id and the original server message are never lost.
 */
sealed interface ApiResult<out T> {
    data class Success<T>(val value: T) : ApiResult<T>
    data class Failure(val error: ApiError) : ApiResult<Nothing>
}

fun <T> ApiResult<T>.getOrNull(): T? = (this as? ApiResult.Success)?.value

fun ApiResult<*>.errorOrNull(): ApiError? = (this as? ApiResult.Failure)?.error
