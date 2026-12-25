package cn.ogay.wta.core.data

/** Token expiry, renewal and pasted-token validation rules. */
object TokenPolicy {
    const val DAY_MS = 24L * 60L * 60L * 1000L
    const val RENEW_THRESHOLD_MS = 2L * DAY_MS
    const val RENEW_FALLBACK_MS = 7L * DAY_MS
    private const val MAX_TOKEN_LENGTH = 8192

    /**
     * The login response has historically used either seconds or milliseconds.
     * The renewal endpoint returns milliseconds directly.
     */
    fun expiryFromApi(raw: Long): Long? {
        if (raw <= 0) return null
        return if (raw < 100_000_000_000L) raw * 1000L else raw
    }

    fun needsRenew(expireAtMs: Long?, nowMs: Long): Boolean =
        expireAtMs == null || expireAtMs - nowMs < RENEW_THRESHOLD_MS

    fun fallbackRenewedExpiry(expireAtMs: Long?, nowMs: Long): Long =
        maxOf(expireAtMs ?: 0L, nowMs) + RENEW_FALLBACK_MS

    fun normalizeToken(raw: String): String {
        val trimmed = raw.trim()
        val token = when {
            trimmed.equals("Bearer", ignoreCase = true) -> ""
            trimmed.startsWith("Bearer ", ignoreCase = true) -> trimmed.substring(7).trim()
            else -> trimmed
        }
        require(token.isNotEmpty()) { "请输入 Token" }
        require(token.length <= MAX_TOKEN_LENGTH) { "Token 格式无效，请只粘贴 Token 内容" }
        require(token.all { it.code in 33..126 }) { "Token 格式无效，请只粘贴 Token 内容" }
        return token
    }
}
