package cn.ogay.wta.core.data

data class CachedAccount(
    val playerId: String?,
    val nickname: String?,
    val tokenHint: String,
)

/** Persisted credentials and the last session metadata. */
data class StoredSession(
    val token: String? = null,
    val playerId: String? = null,
    val nickname: String? = null,
    val expireAtMs: Long? = null,
    val cachedToken: String? = null,
    val cachedPlayerId: String? = null,
    val cachedNickname: String? = null,
    val cachedExpireAtMs: Long? = null,
    val sessionVersion: Long = 0L,
    // A preference for this signed-in account, never evidence of a live OS grant.
    val touchUid: Long? = null,
    val touchBackend: String? = null,
) {
    fun toCachedAccount(): CachedAccount? {
        val cached = cachedToken?.takeIf { it.isNotBlank() } ?: return null
        return CachedAccount(
            playerId = cachedPlayerId?.takeIf { it.isNotBlank() },
            nickname = cachedNickname?.takeIf { it.isNotBlank() },
            tokenHint = cached.takeLast(4),
        )
    }

    fun withoutCurrent(): StoredSession = copy(
        token = null,
        playerId = null,
        nickname = null,
        expireAtMs = null,
        touchUid = null,
        touchBackend = null,
        sessionVersion = sessionVersion + 1,
    )

    fun withoutCached(): StoredSession = copy(
        cachedToken = null,
        cachedPlayerId = null,
        cachedNickname = null,
        cachedExpireAtMs = null,
    )

    /** Remove only matching credentials, bumping the version once even if both slots match. */
    fun invalidated(token: String): StoredSession {
        if (this.token != token && cachedToken != token) return this
        val updated = if (this.token == token) withoutCurrent() else copy(sessionVersion = sessionVersion + 1)
        return if (cachedToken == token) updated.withoutCached() else updated
    }

    fun cleared(): StoredSession = StoredSession(sessionVersion = sessionVersion + 1)
}

/** Persistent backing store for [SessionManager]; implemented with DataStore. */
interface SessionStore {
    suspend fun read(): StoredSession

    suspend fun write(session: StoredSession)
}
