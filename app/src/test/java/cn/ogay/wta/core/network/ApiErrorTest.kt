package cn.ogay.wta.core.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ApiErrorTest {
    @Test
    fun rateLimitedKeepsServerMessageCodeAndRequestId() {
        val error = ApiError(
            kind = ApiErrorKind.RATE_LIMITED,
            code = 10007,
            httpStatus = 403,
            serverMessage = "Access forbidden",
            requestId = "request-1",
        )

        val text = error.displayText()

        assertTrue(text.contains("请求过于频繁"))
        assertTrue(text.contains("Access forbidden"))
        assertTrue(text.contains("10007:request-1"))
    }

    @Test
    fun businessErrorUsesServerMessageEvenForUnknownCodes() {
        val error = ApiError(
            kind = ApiErrorKind.BUSINESS,
            code = 424242,
            serverMessage = "服务端自定义提示",
            requestId = "rid",
        )

        assertEquals("服务端自定义提示 [424242:rid]", error.displayText())
    }

    @Test
    fun authErrorKeepsServerMessage() {
        val error = ApiError(
            kind = ApiErrorKind.AUTH,
            code = 10003,
            httpStatus = 401,
            serverMessage = "Invalid token",
        )

        val text = error.displayText()

        assertTrue(text.contains("Invalid token"))
        assertTrue(text.contains("登录已失效"))
        assertTrue(text.endsWith("[10003]"))
    }

    @Test
    fun networkAndValidationErrorsUseLocalDetail() {
        val network = HttpErrorMapper.fromTransport(java.net.ConnectException("refused"))
        assertEquals(ApiErrorKind.NETWORK, network.kind)
        assertTrue(network.displayText().contains("网络"))

        val validation = ApiError.validation("请输入 Token")
        assertEquals(ApiErrorKind.VALIDATION, validation.kind)
        assertEquals("请输入 Token", validation.displayText())
    }

    @Test
    fun authFailurePredicateOnlyMatchesAuthKind() {
        assertTrue(ApiError(ApiErrorKind.AUTH).isAuthFailure)
        assertFalse(ApiError(ApiErrorKind.BUSINESS).isAuthFailure)
    }
}
