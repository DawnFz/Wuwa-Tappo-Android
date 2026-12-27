package cn.ogay.wta.core.data

import cn.ogay.wta.core.model.ApiCodes
import cn.ogay.wta.core.model.UserProfile
import cn.ogay.wta.core.network.ApiError
import cn.ogay.wta.core.network.ApiErrorKind
import cn.ogay.wta.core.network.ApiResult
import cn.ogay.wta.input.TouchMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException

/**
 * Owns authentication state, DataStore persistence, profile single-flight and
 * token renewal. State transitions are serialized with one mutex so a login or
 * cold start cannot fan out multiple /api/frontend/user/me requests.
 *
 * `logout()` clears only the current token and intentionally keeps the cached
 * token for the login page's quick sign-in; use [forgetLocalSession] to remove
 * both credentials.
 */
class SessionManager(
    private val store: SessionStore,
    private val authApi: AuthApi,
    private val tokenHolder: SessionTokenHolder,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val mutex = Mutex()
    private val _state = MutableStateFlow<SessionState>(SessionState.Loading)
    val state: StateFlow<SessionState> = _state.asStateFlow()
    private val _profile = MutableStateFlow<UserProfile?>(null)
    val profile: StateFlow<UserProfile?> = _profile.asStateFlow()
    private val _cachedAccount = MutableStateFlow<CachedAccount?>(null)
    val cachedAccount: StateFlow<CachedAccount?> = _cachedAccount.asStateFlow()

    private var profileSnapshot: ProfileSnapshot? = null
    @Volatile
    private var silentSyncAllowedAtMs: Long = 0L
    private val loginGeneration = MutableStateFlow(0L)
    internal val loginEpoch = loginGeneration.asStateFlow()

    /** Returns the active session token only while signed in. */
    fun currentToken(): String? =
        if (state.value is SessionState.SignedIn) tokenHolder.token() else null

    /** An input grant belongs to one login, not just to a potentially reused user id. */
    internal fun clickOwner(): ClickOwner? {
        val uid = profile.value?.id ?: return null
        if (uid <= 0 || state.value !is SessionState.SignedIn || tokenHolder.token() == null) return null
        return ClickOwner(uid, loginEpoch.value)
    }

    /** Restore only the original selection, never a grant or an unrecognized fallback provider. */
    internal suspend fun touchMode(owner: ClickOwner): TouchMode? = mutex.withLock {
        if (owner != clickOwner()) return@withLock null
        val stored = store.read()
        if (stored.token != tokenHolder.token() || stored.touchUid != owner.uid) return@withLock null
        TouchMode.entries.firstOrNull { it.name == stored.touchBackend }
    }

    /** Serialize opt-in and opt-out with login, logout and invalidation in the same DataStore record. */
    internal suspend fun setTouchMode(owner: ClickOwner, mode: TouchMode?): Boolean = mutex.withLock {
        if (owner != clickOwner()) return@withLock false
        val stored = store.read()
        // Never replace a session with empty preferences after a failed read.
        if (stored.token != tokenHolder.token()) throw IOException("Session storage unavailable")
        val updated = stored.copy(touchUid = mode?.let { owner.uid }, touchBackend = mode?.name)
        if (updated != stored) store.write(updated)
        true
    }

    /** Merge only a confirmed total, never overwriting a newer outfit, room or consumption value. */
    internal suspend fun acknowledgeClicks(owner: ClickOwner, gross: Long) = mutex.withLock {
        if (owner != clickOwner()) return@withLock
        val current = _profile.value ?: return@withLock
        if (gross <= (current.totalClickCount ?: 0)) return@withLock
        val updated = current.copy(totalClickCount = gross)
        _profile.value = updated
        profileSnapshot = profileSnapshot?.copy(profile = updated)
    }

    /** Apply a confirmed chest open atomically to the cached profile for this login owner. */
    internal suspend fun applyChestOpen(
        owner: ClickOwner,
        gross: Long,
        clickConsume: Long,
        leftNextTimeMs: Long?,
        rightNextTimeMs: Long?,
    ) = mutex.withLock {
        if (owner != clickOwner()) return@withLock
        val current = _profile.value ?: return@withLock
        val nextTotal = maxOf(current.totalClickCount ?: 0L, gross)
        val nextConsume = ((current.totalClickConsume ?: 0L).coerceAtLeast(0L) + clickConsume.coerceAtLeast(0L))
            .coerceAtMost(MAX_CLICK_TOTAL)
        val now = clock()
        val updated = current.copy(
            totalClickCount = nextTotal,
            totalClickConsume = nextConsume,
            leftTreasureChest = leftNextTimeMs ?: current.leftTreasureChest,
            rightTreasureChest = rightNextTimeMs ?: current.rightTreasureChest,
        )
        _profile.value = updated
        profileSnapshot = profileSnapshot?.let { snap ->
            if (leftNextTimeMs != null && rightNextTimeMs != null) {
                snap.copy(profile = updated, fetchedAtMs = now)
            } else {
                snap.copy(profile = updated)
            }
        }
        silentSyncAllowedAtMs = maxOf(silentSyncAllowedAtMs, now + PROFILE_FRESH_MS)
    }

    /** A delayed authentication error on an old socket must not log the next account out. */
    internal suspend fun invalidateClickOwner(owner: ClickOwner) = mutex.withLock {
        if (owner != clickOwner()) return@withLock
        val token = tokenHolder.token() ?: return@withLock
        invalidateTokenLocked(store.read(), token)
    }

    suspend fun restore(): RestoreResult = mutex.withLock {
        restoreLocked()
    }

    private suspend fun restoreLocked(): RestoreResult {
        val stored = store.read()
        tokenHolder.set(stored.token)
        _cachedAccount.value = stored.toCachedAccount()
        val token = stored.token?.takeIf { it.isNotBlank() }
            ?: return noStoredSession()

        return when (val result = authApi.fetchProfile(token)) {
            is ApiResult.Failure -> {
                if (result.error.isAuthFailure) {
                    invalidateTokenLocked(stored, token)
                    RestoreResult.Failed(result.error, hasStoredToken = false)
                } else {
                    RestoreResult.Failed(result.error, hasStoredToken = true)
                }
            }

            is ApiResult.Success -> {
                val profile = result.value
                val now = clock()
                var updated = stored.copy(
                    playerId = profile.playerId,
                    nickname = profile.nickname,
                )
                if (updated.cachedToken == token) {
                    updated = updated.copy(
                        cachedPlayerId = profile.playerId,
                        cachedNickname = profile.nickname,
                    )
                }
                var expireAtMs = updated.expireAtMs
                when (val renewal = renewIfNeededLocked(token, expireAtMs, now)) {
                    is RenewalOutcome.Invalid -> {
                        invalidateTokenLocked(updated, token)
                        return RestoreResult.Failed(renewal.error, hasStoredToken = false)
                    }

                    is RenewalOutcome.Updated -> {
                        expireAtMs = renewal.expireAtMs
                        updated = updated.copy(expireAtMs = expireAtMs)
                        if (updated.cachedToken == token) {
                            updated = updated.copy(cachedExpireAtMs = expireAtMs)
                        }
                    }

                    RenewalOutcome.Unchanged -> Unit
                }
                if (updated != stored) store.write(updated)
                tokenHolder.set(token)
                profileSnapshot = ProfileSnapshot(token, profile, now)
                silentSyncAllowedAtMs = now + PROFILE_FRESH_MS
                _profile.value = profile
                _cachedAccount.value = updated.toCachedAccount()
                _state.value = SessionState.SignedIn(
                    playerId = profile.playerId,
                    nickname = profile.nickname,
                    expireAtMs = expireAtMs,
                )
                RestoreResult.Restored(profile)
            }
        }
    }

    private fun noStoredSession(): RestoreResult {
        tokenHolder.set(null)
        profileSnapshot = null
        silentSyncAllowedAtMs = 0L
        _profile.value = null
        _state.value = SessionState.SignedOut
        return RestoreResult.NoSession
    }

    /** Remaining wait before the next silent profile sync is allowed (0 means ready now). */
    fun nextSilentSyncDelayMs(): Long {
        if (state.value !is SessionState.SignedIn || tokenHolder.token() == null) return PROFILE_FRESH_MS
        val remaining = silentSyncAllowedAtMs - clock()
        return if (remaining in 1L..SILENT_RATE_LIMIT_BACKOFF_MS) remaining else 0L
    }

    /**
     * Best-effort profile refresh shared by unlock, foreground resume, click report acks
     * and ready-chest overlay checks. All callers share one single-flight lock, one
     * 3-minute freshness window and failure/rate-limit backoff so rapid events never spam.
     */
    suspend fun syncProfileSilently(): Boolean = mutex.withLock {
        val token = tokenHolder.token() ?: return@withLock false
        if (_state.value !is SessionState.SignedIn) return@withLock false
        val now = clock()
        val remaining = silentSyncAllowedAtMs - now
        if (remaining in 1L..SILENT_RATE_LIMIT_BACKOFF_MS) return@withLock false
        val cached = profileSnapshot
        if (cached != null && cached.token == token && now - cached.fetchedAtMs in 0L until PROFILE_FRESH_MS) {
            silentSyncAllowedAtMs = cached.fetchedAtMs + PROFILE_FRESH_MS
            return@withLock false
        }
        when (val result = authApi.fetchProfile(token)) {
            is ApiResult.Failure -> {
                if (result.error.isAuthFailure) {
                    invalidateTokenLocked(store.read(), token)
                } else {
                    val backoff = if (
                        result.error.kind == ApiErrorKind.RATE_LIMITED ||
                        result.error.code == ApiCodes.RATE_LIMITED
                    ) {
                        SILENT_RATE_LIMIT_BACKOFF_MS
                    } else {
                        SILENT_FAILURE_BACKOFF_MS
                    }
                    silentSyncAllowedAtMs = clock() + backoff
                }
                false
            }

            is ApiResult.Success -> {
                val fetchedAt = clock()
                val profile = result.value
                profileSnapshot = ProfileSnapshot(token, profile, fetchedAt)
                silentSyncAllowedAtMs = fetchedAt + PROFILE_FRESH_MS
                _profile.value = profile
                val currentState = _state.value
                if (currentState is SessionState.SignedIn) {
                    _state.value = currentState.copy(
                        playerId = profile.playerId,
                        nickname = profile.nickname,
                    )
                }
                true
            }
        }
    }

    /**
     * Refreshes the profile at most once per token and caches it for a short
     * period; concurrent callers share the result.
     */
    suspend fun ensureProfile(force: Boolean = false): ApiResult<UserProfile> = mutex.withLock {
        val token = tokenHolder.token()
            ?: return@withLock ApiResult.Failure(
                ApiError(kind = ApiErrorKind.AUTH, detail = "尚未登录"),
            )
        val now = clock()
        val cached = profileSnapshot
        if (!force && cached != null && cached.token == token && now - cached.fetchedAtMs in 0L until PROFILE_FRESH_MS) {
            return@withLock ApiResult.Success(cached.profile)
        }

        when (val result = authApi.fetchProfile(token)) {
            is ApiResult.Failure -> {
                if (result.error.isAuthFailure) {
                    invalidateTokenLocked(store.read(), token)
                }
                result
            }

            is ApiResult.Success -> {
                val fetchedAt = clock()
                val profile = result.value
                profileSnapshot = ProfileSnapshot(token, profile, fetchedAt)
                silentSyncAllowedAtMs = fetchedAt + PROFILE_FRESH_MS
                _profile.value = profile
                val currentState = _state.value
                _state.value = if (currentState is SessionState.SignedIn) {
                    currentState.copy(
                        playerId = profile.playerId,
                        nickname = profile.nickname,
                    )
                } else {
                    val stored = store.read()
                    val expireAt = if (stored.token == token) stored.expireAtMs else null
                    SessionState.SignedIn(profile.playerId, profile.nickname, expireAt)
                }
                result
            }
        }
    }

    suspend fun requestUidCode(playerId: Long): ApiResult<Unit> {
        if (playerId <= 0L) {
            return ApiResult.Failure(ApiError.validation("请输入正确的玩家 ID"))
        }
        return authApi.requestUidCode(playerId)
    }

    suspend fun signInWithUid(playerId: Long, code: Int): ApiResult<UserProfile> = mutex.withLock {
        if (playerId <= 0L) {
            return@withLock ApiResult.Failure(ApiError.validation("请输入正确的玩家 ID"))
        }
        if (code !in 0..999_999) {
            return@withLock ApiResult.Failure(ApiError.validation("请输入 6 位验证码"))
        }

        val issued = when (val result = authApi.loginWithUid(playerId, code)) {
            is ApiResult.Failure -> return@withLock result
            is ApiResult.Success -> result.value
        }
        val profile = when (val result = authApi.fetchProfile(issued.token)) {
            is ApiResult.Failure -> return@withLock result
            is ApiResult.Success -> result.value
        }
        completeSignInLocked(
            token = issued.token,
            profile = profile,
            expireAtMs = issued.expireAtMs,
        )
    }

    suspend fun signInWithToken(rawToken: String): ApiResult<UserProfile> = mutex.withLock {
        val token = try {
            TokenPolicy.normalizeToken(rawToken)
        } catch (error: IllegalArgumentException) {
            return@withLock ApiResult.Failure(ApiError.validation(error.message ?: "Token 格式无效"))
        }
        val profile = when (val result = authApi.fetchProfile(token)) {
            is ApiResult.Failure -> return@withLock result
            is ApiResult.Success -> result.value
        }
        completeSignInLocked(token = token, profile = profile, expireAtMs = null)
    }

    suspend fun signInWithCachedToken(): ApiResult<UserProfile> = mutex.withLock {
        val stored = store.read()
        val token = stored.cachedToken?.takeIf { it.isNotBlank() }
            ?: return@withLock ApiResult.Failure(ApiError.validation("没有可用的缓存 Token"))
        val profile = when (val result = authApi.fetchProfile(token)) {
            is ApiResult.Failure -> {
                if (result.error.isAuthFailure) {
                    invalidateTokenLocked(stored, token)
                }
                return@withLock result
            }

            is ApiResult.Success -> result.value
        }
        completeSignInLocked(
            token = token,
            profile = profile,
            expireAtMs = stored.cachedExpireAtMs,
        )
    }

    /**
     * The explicit logout is local-only and keeps the cached token for the login
     * screen's quick sign-in, matching the behaviour of the original app. Use
     * [forgetLocalSession] to remove both credentials.
     */
    /**
     * Mirrors the room number into the cached profile after a successful room
     * create/join/leave. This is a local-only update (no request) and is
     * serialized with profile writes so it cannot overwrite a newer appearance.
     */
    suspend fun updateRoomNo(roomNo: String) = mutex.withLock {
        val current = _profile.value ?: return@withLock
        if (current.roomNo == roomNo) return@withLock
        val updated = current.copy(roomNo = roomNo)
        _profile.value = updated
        profileSnapshot = profileSnapshot?.copy(profile = updated)
    }

    /**
     * Replaces the in-memory profile after a successful appearance write. The
     * server returns the full user object for that route, so no extra /user/me
     * request is needed. A failed profile write never reaches this method.
     */
    suspend fun replaceProfileAfterWrite(profile: UserProfile) = mutex.withLock {
        val token = tokenHolder.token() ?: return@withLock
        val now = clock()
        val merged = profile.preserveClickCountsFrom(_profile.value)
        profileSnapshot = ProfileSnapshot(token, merged, now)
        silentSyncAllowedAtMs = now + PROFILE_FRESH_MS
        _profile.value = merged
        val stored = store.read()
        if (stored.token == token) {
            var updated = stored.copy(
                playerId = merged.playerId,
                nickname = merged.nickname,
            )
            if (updated.cachedToken == token) {
                updated = updated.copy(
                    cachedPlayerId = profile.playerId,
                    cachedNickname = profile.nickname,
                )
            }
            if (updated != stored) store.write(updated)
            _cachedAccount.value = updated.toCachedAccount()
            val currentState = _state.value
            if (currentState is SessionState.SignedIn) {
                _state.value = currentState.copy(
                    playerId = profile.playerId,
                    nickname = profile.nickname,
                )
            }
        }
    }

    /**
     * Clears the active token after any authenticated request reports an auth
     * failure. Repositories call this for their write routes so the UI returns
     * to the login screen even when /user/me is not involved.
     */
    suspend fun invalidateCurrentSession() = mutex.withLock {
        val stored = store.read()
        val token = tokenHolder.token() ?: stored.token
        if (token != null) invalidateTokenLocked(stored, token)
    }

    suspend fun logout() = mutex.withLock {
        val stored = store.read()
        val cleared = stored.withoutCurrent()
        if (cleared != stored) store.write(cleared)
        tokenHolder.set(null)
        profileSnapshot = null
        silentSyncAllowedAtMs = 0L
        _profile.value = null
        _state.value = SessionState.SignedOut
        _cachedAccount.value = cleared.toCachedAccount()
    }

    suspend fun forgetCachedToken() = mutex.withLock {
        val stored = store.read()
        val cleared = stored.withoutCached()
        if (cleared != stored) store.write(cleared)
        _cachedAccount.value = cleared.toCachedAccount()
    }

    suspend fun forgetLocalSession() = mutex.withLock {
        val stored = store.read()
        val cleared = stored.cleared()
        store.write(cleared)
        tokenHolder.set(null)
        profileSnapshot = null
        silentSyncAllowedAtMs = 0L
        _profile.value = null
        _state.value = SessionState.SignedOut
        _cachedAccount.value = null
    }

    private suspend fun completeSignInLocked(
        token: String,
        profile: UserProfile,
        expireAtMs: Long?,
    ): ApiResult<UserProfile> {
        val now = clock()
        var expiry = expireAtMs
        when (val renewal = renewIfNeededLocked(token, expiry, now)) {
            is RenewalOutcome.Invalid -> {
                invalidateTokenLocked(store.read(), token)
                return ApiResult.Failure(renewal.error)
            }

            is RenewalOutcome.Updated -> expiry = renewal.expireAtMs
            RenewalOutcome.Unchanged -> Unit
        }

        val previous = store.read()
        val next = StoredSession(
            token = token,
            playerId = profile.playerId,
            nickname = profile.nickname,
            expireAtMs = expiry,
            cachedToken = token,
            cachedPlayerId = profile.playerId,
            cachedNickname = profile.nickname,
            cachedExpireAtMs = expiry,
            sessionVersion = previous.sessionVersion + 1L,
        )
        store.write(next)
        loginGeneration.value++
        tokenHolder.set(token)
        profileSnapshot = ProfileSnapshot(token, profile, now)
        silentSyncAllowedAtMs = now + PROFILE_FRESH_MS
        _profile.value = profile
        _cachedAccount.value = next.toCachedAccount()
        _state.value = SessionState.SignedIn(
            playerId = profile.playerId,
            nickname = profile.nickname,
            expireAtMs = expiry,
        )
        return ApiResult.Success(profile)
    }

    private suspend fun renewIfNeededLocked(
        token: String,
        expireAtMs: Long?,
        nowMs: Long,
    ): RenewalOutcome {
        if (!TokenPolicy.needsRenew(expireAtMs, nowMs)) {
            return RenewalOutcome.Unchanged
        }
        return when (val result = authApi.renewToken(token)) {
            is ApiResult.Failure -> {
                if (result.error.isAuthFailure) {
                    RenewalOutcome.Invalid(result.error)
                } else {
                    RenewalOutcome.Unchanged
                }
            }

            is ApiResult.Success -> {
                val renewedExpiry = result.value
                    ?: TokenPolicy.fallbackRenewedExpiry(expireAtMs, nowMs)
                RenewalOutcome.Updated(renewedExpiry)
            }
        }
    }

    private suspend fun invalidateTokenLocked(stored: StoredSession, token: String) {
        val cleared = stored.invalidated(token)
        if (cleared != stored) store.write(cleared)
        if (stored.token == token) {
            if (tokenHolder.token() == token) tokenHolder.set(null)
            profileSnapshot = null
            silentSyncAllowedAtMs = 0L
            _profile.value = null
            _state.value = SessionState.SignedOut
        }
        _cachedAccount.value = cleared.toCachedAccount()
    }

    private data class ProfileSnapshot(
        val token: String,
        val profile: UserProfile,
        val fetchedAtMs: Long,
    )

    private sealed interface RenewalOutcome {
        data object Unchanged : RenewalOutcome
        data class Updated(val expireAtMs: Long) : RenewalOutcome
        data class Invalid(val error: ApiError) : RenewalOutcome
    }

    internal companion object {
        internal const val PROFILE_FRESH_MS = 3L * 60L * 1000L
        internal const val SILENT_FAILURE_BACKOFF_MS = 2L * 60L * 1000L
        internal const val SILENT_RATE_LIMIT_BACKOFF_MS = 10L * 60L * 1000L
    }
}
