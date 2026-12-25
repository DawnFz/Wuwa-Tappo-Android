package cn.ogay.wta.core.network

import cn.ogay.wta.core.model.ApiCodes
import okhttp3.Headers
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

object HttpErrorMapper {
    private const val MAX_MESSAGE_LENGTH = 500

    fun fromTransport(error: IOException): ApiError = when (error) {
        is SocketTimeoutException -> ApiError(
            kind = ApiErrorKind.TIMEOUT,
            detail = "请求超时，请稍后重试",
        )

        is InterruptedIOException -> ApiError(
            kind = ApiErrorKind.TIMEOUT,
            detail = "请求超时，请稍后重试",
        )

        is UnknownHostException -> ApiError(
            kind = ApiErrorKind.NETWORK,
            detail = "无法解析服务器地址，请检查网络",
        )

        is ConnectException -> ApiError(
            kind = ApiErrorKind.NETWORK,
            detail = "无法连接服务器，请检查网络",
        )

        else -> ApiError(
            kind = ApiErrorKind.NETWORK,
            detail = "网络连接失败，请检查网络",
        )
    }

    fun fromHttpResponse(
        statusCode: Int,
        headers: Headers,
        bodyText: String,
        envelope: ApiEnvelope?,
    ): ApiError {
        val headerRequestId = headers["X-Request-ID"]?.takeIf { it.isNotBlank() }
        val code = envelope?.code
        val authFailure = code != null && ApiCodes.isAuthFailure(code)
        val rateLimited = code == ApiCodes.RATE_LIMITED || statusCode == 429

        val kind = when {
            authFailure -> ApiErrorKind.AUTH
            rateLimited -> ApiErrorKind.RATE_LIMITED
            statusCode == 401 -> ApiErrorKind.AUTH
            statusCode == 408 || statusCode in 500..599 -> ApiErrorKind.TRANSIENT
            statusCode !in 200..299 -> ApiErrorKind.HTTP
            else -> ApiErrorKind.BUSINESS
        }

        val serverMessage = when {
            envelope != null -> envelope.message?.take(MAX_MESSAGE_LENGTH)
            else -> bodyText.trim().take(MAX_MESSAGE_LENGTH).takeIf { it.isNotEmpty() }
        }

        return ApiError(
            kind = kind,
            code = code,
            httpStatus = statusCode,
            serverMessage = serverMessage,
            requestId = envelope?.requestId?.takeIf { it.isNotBlank() } ?: headerRequestId,
        )
    }
}
