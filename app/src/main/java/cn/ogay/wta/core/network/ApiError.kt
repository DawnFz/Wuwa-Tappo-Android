package cn.ogay.wta.core.network

enum class ApiErrorKind {
    AUTH,
    RATE_LIMITED,
    NETWORK,
    TIMEOUT,
    TRANSIENT,
    HTTP,
    BUSINESS,
    PARSE,
    VALIDATION,
    LOCAL,
}

/**
 * Structured API failure. [serverMessage] is kept verbatim; UI text may add a
 * localized prefix but must include the server message, code and request id.
 */
data class ApiError(
    val kind: ApiErrorKind,
    val code: Int? = null,
    val httpStatus: Int? = null,
    val serverMessage: String? = null,
    val requestId: String? = null,
    val detail: String? = null,
) {
    val isAuthFailure: Boolean
        get() = kind == ApiErrorKind.AUTH

    fun displayText(): String {
        val base = when (kind) {
            ApiErrorKind.BUSINESS,
            ApiErrorKind.VALIDATION,
            ApiErrorKind.LOCAL,
            -> serverMessage ?: detail ?: "操作失败"

            ApiErrorKind.AUTH -> prefixed("登录已失效，请重新登录", serverMessage ?: detail)
            ApiErrorKind.RATE_LIMITED -> prefixed("请求过于频繁，请稍后重试", serverMessage ?: detail)
            ApiErrorKind.NETWORK -> detail ?: "网络连接失败，请检查网络"
            ApiErrorKind.TIMEOUT -> detail ?: "请求超时，请稍后重试"
            ApiErrorKind.TRANSIENT -> prefixed("服务暂时不可用，请稍后重试", serverMessage ?: detail)
            ApiErrorKind.PARSE -> detail ?: "服务器返回数据无法解析"
            ApiErrorKind.HTTP -> prefixed(
                "请求失败" + (httpStatus?.let { "（HTTP $it）" } ?: ""),
                serverMessage ?: detail,
            )
        }
        return base + suffix()
    }

    private fun suffix(): String {
        val id = requestId?.takeIf { it.isNotBlank() }
        return when {
            code != null && id != null -> " [$code:$id]"
            code != null -> " [$code]"
            id != null -> " [requestId:$id]"
            else -> ""
        }
    }

    private fun prefixed(prefix: String, message: String?): String =
        if (message.isNullOrBlank()) prefix else "$prefix：$message"

    companion object {
        fun validation(message: String): ApiError =
            ApiError(kind = ApiErrorKind.VALIDATION, detail = message)
    }
}
