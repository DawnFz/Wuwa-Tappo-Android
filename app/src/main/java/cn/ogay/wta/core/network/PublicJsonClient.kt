package cn.ogay.wta.core.network

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import java.io.IOException

/**
 * Fetches public JSON documents (CDN metadata) that are not wrapped in an API
 * envelope. Requests are tagged as unauthenticated.
 */
class PublicJsonClient(
    private val transport: HttpTransport,
    private val json: Json,
    private val retryPolicy: RetryPolicy = RetryPolicy(),
    private val sleeper: Sleeper = DefaultSleeper,
) {
    suspend fun getJson(url: String): ApiResult<JsonElement> =
        retryApiCalls(retryable = true, policy = retryPolicy, sleeper = sleeper) {
            executeOnce(url)
        }

    private suspend fun executeOnce(url: String): ApiResult<JsonElement> {
        val httpUrl = url.toHttpUrlOrNull()
            ?: return ApiResult.Failure(ApiError(ApiErrorKind.LOCAL, detail = "资源地址无效"))
        val request = Request.Builder()
            .url(httpUrl)
            .withAuth(RequestAuth.None)
            .get()
            .build()

        val response = try {
            transport.execute(request)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: IOException) {
            return ApiResult.Failure(HttpErrorMapper.fromTransport(error))
        }

        val bodyText = response.bodyText()
        if (response.statusCode !in 200..299) {
            return ApiResult.Failure(
                HttpErrorMapper.fromHttpResponse(
                    statusCode = response.statusCode,
                    headers = response.headers,
                    bodyText = bodyText,
                    envelope = null,
                ),
            )
        }

        if (bodyText.isBlank()) {
            return ApiResult.Failure(
                ApiError(
                    kind = ApiErrorKind.PARSE,
                    httpStatus = response.statusCode,
                    requestId = response.requestId(),
                    detail = "资源内容为空",
                ),
            )
        }

        return try {
            ApiResult.Success(json.parseToJsonElement(bodyText))
        } catch (error: SerializationException) {
            ApiResult.Failure(
                ApiError(
                    kind = ApiErrorKind.PARSE,
                    httpStatus = response.statusCode,
                    requestId = response.requestId(),
                    detail = "资源数据无法解析",
                ),
            )
        } catch (error: IllegalArgumentException) {
            ApiResult.Failure(
                ApiError(
                    kind = ApiErrorKind.PARSE,
                    httpStatus = response.statusCode,
                    requestId = response.requestId(),
                    detail = "资源数据无法解析",
                ),
            )
        }
    }
}
