package cn.ogay.wta.core.model

object ApiCodes {
    const val RATE_LIMITED = 10007
    private val authFailures = setOf(10002, 10003, 90002)

    fun isSuccess(code: Int): Boolean = code == 0 || code == 200

    fun isAuthFailure(code: Int): Boolean = code in authFailures
}
