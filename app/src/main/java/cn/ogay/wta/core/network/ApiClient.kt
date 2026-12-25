package cn.ogay.wta.core.network

import cn.ogay.wta.core.model.ApiCodes
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import kotlinx.coroutines.CancellationException

/**
 * JSON API client for the configured API host. It decodes the enveloped
 * `{code, message, data}` responses, classifies failures and applies bounded
 * retries only to callers that opt in (idempotent reads).
 */
class ApiClient(
    baseUrl: String,
    private val transport: HttpTransport,
    private val json: Json,
    private val retryPolicy: RetryPolicy = RetryPolicy(),
    private val sleeper: Sleeper = DefaultSleeper,
    private val envelopeParser: ApiEnvelopeParser = ApiEnvelopeParser(json),
) {
    private val baseUrl: String = baseUrl.trimEnd('/')

    init {
        require(this.baseUrl.startsWith("http://") || this.baseUrl.startsWith("https://")) {
            "API base URL must be http(s)"
        }
    }

    suspend fun get(
        path: String,
        auth: RequestAuth = RequestAuth.Session,
        retryable: Boolean = true,
    ): ApiResult<JsonElement?> = executeWithRetry(retryable) {
        executeOnce(HttpMethod.GET, path, auth, body = null)
    }

    suspend fun post(
        path: String,
        body: JsonElement,
        auth: RequestAuth = RequestAuth.Session,
        retryable: Boolean = false,
    ): ApiResult<JsonElement?> = executeWithRetry(retryable) {
        executeOnce(HttpMethod.POST, path, auth, body)
    }

    suspend fun put(
        path: String,
        body: JsonElement,
        auth: RequestAuth = RequestAuth.Session,
        retryable: Boolean = false,
    ): ApiResult<JsonElement?> = executeWithRetry(retryable) {
        executeOnce(HttpMethod.PUT, path, auth, body)
    }

    suspend fun delete(
        path: String,
        body: JsonElement,
        auth: RequestAuth = RequestAuth.Session,
        retryable: Boolean = false,
    ): ApiResult<JsonElement?> = executeWithRetry(retryable) {
        executeOnce(HttpMethod.DELETE, path, auth, body)
    }

    private suspend fun executeWithRetry(
        retryable: Boolean,
        call: suspend () -> ApiResult<JsonElement?>,
    ): ApiResult<JsonElement?> = retryApiCalls(retryable, retryPolicy, sleeper, call)

    private suspend fun executeOnce(
        method: HttpMethod,
        path: String,
        auth: RequestAuth,
        body: JsonElement?,
    ): ApiResult<JsonElement?> {
        val url = "$baseUrl/${path.trimStart('/')}".toHttpUrlOrNull()
            ?: return ApiResult.Failure(ApiError(ApiErrorKind.LOCAL, detail = "请求地址无效"))

        val builder = Request.Builder()
            .url(url)
            .withAuth(auth)
        val request = when (method) {
            HttpMethod.GET -> builder.get().build()
            HttpMethod.POST -> {
                val payload = requireNotNull(body) { "POST body is required" }.toString()
                builder.post(payload.toRequestBody(JSON_MEDIA_TYPE)).build()
            }

            HttpMethod.PUT -> {
                val payload = requireNotNull(body) { "PUT body is required" }.toString()
                builder.put(payload.toRequestBody(JSON_MEDIA_TYPE)).build()
            }

            HttpMethod.DELETE -> {
                val payload = requireNotNull(body) { "DELETE body is required" }.toString()
                builder.delete(payload.toRequestBody(JSON_MEDIA_TYPE)).build()
            }
        }

        val response = try {
            transport.execute(request)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: IOException) {
            return ApiResult.Failure(HttpErrorMapper.fromTransport(error))
        }

        val bodyText = response.bodyText()
        val headerRequestId = response.requestId()
        if (response.statusCode !in 200..299) {
            return ApiResult.Failure(
                HttpErrorMapper.fromHttpResponse(
                    statusCode = response.statusCode,
                    headers = response.headers,
                    bodyText = bodyText,
                    envelope = if (bodyText.isBlank()) null else envelopeParser.parse(bodyText),
                ),
            )
        }

        if (bodyText.isBlank()) {
            return ApiResult.Success(null)
        }

        val envelope = envelopeParser.parse(bodyText)
            ?: return ApiResult.Failure(
                ApiError(
                    kind = ApiErrorKind.PARSE,
                    httpStatus = response.statusCode,
                    requestId = headerRequestId,
                    detail = "服务器返回数据无法解析",
                ),
            )

        return if (ApiCodes.isSuccess(envelope.code)) {
            ApiResult.Success(envelope.data)
        } else {
            ApiResult.Failure(
                HttpErrorMapper.fromHttpResponse(
                    statusCode = response.statusCode,
                    headers = response.headers,
                    bodyText = bodyText,
                    envelope = envelope,
                ),
            )
        }
    }

    private enum class HttpMethod {
        GET,
        POST,
        PUT,
        DELETE,
    }

    private companion object {
        val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}
