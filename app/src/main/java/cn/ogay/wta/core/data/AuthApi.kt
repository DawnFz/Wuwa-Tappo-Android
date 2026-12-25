package cn.ogay.wta.core.data

import cn.ogay.wta.core.model.UserProfile
import cn.ogay.wta.core.network.ApiResult

data class IssuedToken(
    val token: String,
    val expireAtMs: Long?,
)

/**
 * Authentication endpoints. Token login validates a pasted token through
 * `/api/frontend/user/me`; there is no separate token-login endpoint.
 */
interface AuthApi {
    suspend fun requestUidCode(playerId: Long): ApiResult<Unit>

    suspend fun loginWithUid(playerId: Long, code: Int): ApiResult<IssuedToken>

    suspend fun fetchProfile(token: String): ApiResult<UserProfile>

    /**
     * Returns a server-provided expiry, or null when the server confirmed renewal
     * without returning a timestamp. Callers then apply the fallback renewal window.
     */
    suspend fun renewToken(token: String): ApiResult<Long?>
}
