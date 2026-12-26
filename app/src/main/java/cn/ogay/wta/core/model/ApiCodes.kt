package cn.ogay.wta.core.model

object ApiCodes {
    const val RATE_LIMITED = 10007
    const val CHEST_CLICK_INVALID = 70003
    const val CHEST_UNAVAILABLE = 70004
    const val CHEST_INSUFFICIENT_CLICKS = 70005
    const val CHEST_COOLDOWN = 70006
    const val CHEST_ACTIVITY_NOT_STARTED = 70008
    private val authFailures = setOf(10002, 10003, 90002)

    fun isSuccess(code: Int): Boolean = code == 0 || code == 200

    fun isAuthFailure(code: Int): Boolean = code in authFailures
}
