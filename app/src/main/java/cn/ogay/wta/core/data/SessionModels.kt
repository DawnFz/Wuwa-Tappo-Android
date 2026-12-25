package cn.ogay.wta.core.data

import cn.ogay.wta.core.model.UserProfile
import cn.ogay.wta.core.network.ApiError

sealed interface SessionState {
    data object Loading : SessionState
    data object SignedOut : SessionState
    data class SignedIn(
        val playerId: String,
        val nickname: String,
        val expireAtMs: Long?,
    ) : SessionState
}

sealed interface RestoreResult {
    data object NoSession : RestoreResult
    data class Restored(val profile: UserProfile) : RestoreResult
    data class Failed(
        val error: ApiError,
        val hasStoredToken: Boolean,
    ) : RestoreResult
}
