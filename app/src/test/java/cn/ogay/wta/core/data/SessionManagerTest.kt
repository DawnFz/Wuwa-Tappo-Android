package cn.ogay.wta.core.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import cn.ogay.wta.core.model.ApiCodes
import cn.ogay.wta.core.model.AppearanceSlot
import cn.ogay.wta.core.model.UserProfile
import cn.ogay.wta.core.network.ApiError
import cn.ogay.wta.core.network.ApiErrorKind
import cn.ogay.wta.core.network.ApiResult
import cn.ogay.wta.input.TouchMode
import cn.ogay.wta.input.TouchSignal
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionManagerTest {
    private val now = 1_700_000_000_000L
    private val farExpiry = now + 30 * TokenPolicy.DAY_MS
    private val profile = UserProfile(
        id = 1,
        nickname = "tester",
        playerId = "123456789",
        roleId = "1407",
    )

    @Test
    fun restoreWithoutStoredTokenReturnsNoSession() = runTest {
        val store = FakeSessionStore()
        val auth = FakeAuthApi()
        val holder = SessionTokenHolder()
        val manager = SessionManager(store, auth, holder) { now }

        val result = manager.restore()

        assertEquals(RestoreResult.NoSession, result)
        assertEquals(SessionState.SignedOut, manager.state.value)
        assertNull(manager.profile.value)
        assertNull(holder.token())
        assertEquals(0, auth.fetchCalls)
    }

    @Test
    fun restoreKeepsStoredTokenAndFetchesProfileOnce() = runTest {
        val store = FakeSessionStore(
            StoredSession(
                token = "stored-token",
                playerId = profile.playerId,
                nickname = profile.nickname,
                expireAtMs = farExpiry,
                cachedToken = "stored-token",
                cachedPlayerId = profile.playerId,
                cachedNickname = profile.nickname,
                cachedExpireAtMs = farExpiry,
            ),
        )
        val auth = FakeAuthApi().apply { profileResult = ApiResult.Success(profile) }
        val holder = SessionTokenHolder()
        val manager = SessionManager(store, auth, holder) { now }

        val result = manager.restore()

        assertTrue(result is RestoreResult.Restored)
        assertEquals(listOf("stored-token"), auth.fetchTokens)
        assertEquals(0, auth.renewCalls)
        assertEquals("stored-token", holder.token())
        assertEquals("stored-token", store.stored.token)
        assertEquals("stored-token", store.stored.cachedToken)
        assertEquals(profile, manager.profile.value)
        val state = manager.state.value as SessionState.SignedIn
        assertEquals(profile.playerId, state.playerId)
        assertEquals(farExpiry, state.expireAtMs)
    }

    @Test
    fun restoreClearsInvalidTokenAndMatchingCachedToken() = runTest {
        val error = ApiError(
            kind = ApiErrorKind.AUTH,
            code = 10003,
            serverMessage = "Invalid token",
            requestId = "rid",
        )
        val store = FakeSessionStore(
            StoredSession(
                token = "bad-token",
                cachedToken = "bad-token",
                sessionVersion = 5,
            ),
        )
        val auth = FakeAuthApi().apply { profileResult = ApiResult.Failure(error) }
        val holder = SessionTokenHolder()
        val manager = SessionManager(store, auth, holder) { now }

        val result = manager.restore()

        assertTrue(result is RestoreResult.Failed)
        assertFalse((result as RestoreResult.Failed).hasStoredToken)
        assertEquals(SessionState.SignedOut, manager.state.value)
        assertNull(holder.token())
        assertNull(store.stored.token)
        assertNull(store.stored.cachedToken)
        assertEquals(6, store.stored.sessionVersion)
        assertEquals("Invalid token", result.error.serverMessage)
    }

    @Test
    fun restoreKeepsTokenOnTransientFailure() = runTest {
        val store = FakeSessionStore(
            StoredSession(token = "stored-token", cachedToken = "stored-token"),
        )
        val auth = FakeAuthApi().apply {
            profileResult = ApiResult.Failure(
                ApiError(kind = ApiErrorKind.NETWORK, detail = "网络连接失败"),
            )
        }
        val holder = SessionTokenHolder()
        val manager = SessionManager(store, auth, holder) { now }

        val result = manager.restore()

        assertTrue(result is RestoreResult.Failed)
        assertTrue((result as RestoreResult.Failed).hasStoredToken)
        assertEquals("stored-token", holder.token())
        assertEquals("stored-token", store.stored.token)
        assertEquals("stored-token", store.stored.cachedToken)
        assertNull(manager.profile.value)
    }

    @Test
    fun ensureProfileSharesOneFetchAcrossConcurrentCallers() = runTest {
        val store = FakeSessionStore()
        val auth = FakeAuthApi().apply { profileResult = ApiResult.Success(profile) }
        val holder = SessionTokenHolder().apply { set("token") }
        val manager = SessionManager(store, auth, holder) { now }

        val results = coroutineScope {
            List(8) {
                async { manager.ensureProfile() }
            }.awaitAll()
        }

        assertTrue(results.all { it is ApiResult.Success })
        assertEquals(1, auth.fetchCalls)
        assertEquals(profile, manager.profile.value)
    }

    @Test
    fun signInWithUidPersistsSessionAndCachedToken() = runTest {
        val store = FakeSessionStore()
        val auth = FakeAuthApi().apply {
            loginResult = ApiResult.Success(IssuedToken("uid-token", farExpiry))
            profileResult = ApiResult.Success(profile)
        }
        val holder = SessionTokenHolder()
        val manager = SessionManager(store, auth, holder) { now }

        val result = manager.signInWithUid(123456789, 123456)

        assertTrue(result is ApiResult.Success)
        assertEquals(listOf(123456789L to 123456), auth.loginRequests)
        assertEquals(listOf("uid-token"), auth.fetchTokens)
        assertEquals(0, auth.renewCalls)
        assertEquals("uid-token", store.stored.token)
        assertEquals("uid-token", store.stored.cachedToken)
        assertEquals(profile.playerId, store.stored.cachedPlayerId)
        assertEquals(farExpiry, store.stored.expireAtMs)
        assertEquals(1, store.stored.sessionVersion)
        assertEquals("uid-token", holder.token())
        assertEquals(profile, manager.profile.value)
        assertNotNull(manager.cachedAccount.value)
        assertTrue(manager.state.value is SessionState.SignedIn)
    }

    @Test
    fun failedCandidateSignInDoesNotClearExistingSession() = runTest {
        val existing = StoredSession(
            token = "existing-token",
            cachedToken = "existing-token",
            expireAtMs = farExpiry,
        )
        val store = FakeSessionStore(existing)
        val auth = FakeAuthApi().apply {
            loginResult = ApiResult.Success(IssuedToken("new-token", farExpiry))
            profileResult = ApiResult.Failure(ApiError(ApiErrorKind.AUTH, detail = "bad"))
        }
        val holder = SessionTokenHolder()
        val manager = SessionManager(store, auth, holder) { now }

        val result = manager.signInWithUid(123456789, 123456)

        assertTrue(result is ApiResult.Failure)
        assertEquals(existing, store.stored)
        assertEquals("existing-token", store.stored.token)
    }

    @Test
    fun signInWithTokenNormalizesInputAndRenewsUnknownExpiry() = runTest {
        val store = FakeSessionStore()
        val renewedExpiry = now + 10 * TokenPolicy.DAY_MS
        val auth = FakeAuthApi().apply {
            profileResult = ApiResult.Success(profile)
            renewResult = ApiResult.Success(renewedExpiry)
        }
        val holder = SessionTokenHolder()
        val manager = SessionManager(store, auth, holder) { now }

        val result = manager.signInWithToken("  Bearer pasted-token  ")

        assertTrue(result is ApiResult.Success)
        assertEquals(listOf("pasted-token"), auth.fetchTokens)
        assertEquals(1, auth.renewCalls)
        assertEquals("pasted-token", store.stored.token)
        assertEquals("pasted-token", store.stored.cachedToken)
        assertEquals(renewedExpiry, store.stored.expireAtMs)
        assertEquals("pasted-token", holder.token())
    }

    @Test
    fun invalidTokenInputFailsWithoutNetworkCalls() = runTest {
        val auth = FakeAuthApi()
        val manager = SessionManager(FakeSessionStore(), auth, SessionTokenHolder()) { now }

        val result = manager.signInWithToken("Bearer ")

        assertTrue(result is ApiResult.Failure)
        assertEquals(ApiErrorKind.VALIDATION, (result as ApiResult.Failure).error.kind)
        assertEquals(0, auth.fetchCalls)
    }

    @Test
    fun cachedTokenSignInUsesSavedToken() = runTest {
        val store = FakeSessionStore(
            StoredSession(
                cachedToken = "cached-token",
                cachedPlayerId = profile.playerId,
                cachedNickname = profile.nickname,
                cachedExpireAtMs = farExpiry,
            ),
        )
        val auth = FakeAuthApi().apply { profileResult = ApiResult.Success(profile) }
        val holder = SessionTokenHolder()
        val manager = SessionManager(store, auth, holder) { now }

        val result = manager.signInWithCachedToken()

        assertTrue(result is ApiResult.Success)
        assertEquals(listOf("cached-token"), auth.fetchTokens)
        assertEquals("cached-token", store.stored.token)
        assertEquals("cached-token", holder.token())
        assertEquals(SessionState.SignedIn(profile.playerId, profile.nickname, farExpiry), manager.state.value)
    }

    @Test
    fun replacingProfileAfterWriteUpdatesStateWithoutAnotherFetch() = runTest {
        val store = FakeSessionStore()
        val auth = FakeAuthApi().apply {
            loginResult = ApiResult.Success(IssuedToken("uid-token", farExpiry))
            profileResult = ApiResult.Success(profile)
        }
        val manager = SessionManager(store, auth, SessionTokenHolder()) { now }
        assertTrue(manager.signInWithUid(123456789, 123456) is ApiResult.Success)
        val before = auth.fetchCalls
        val updated = profile.copy(
            nickname = "renamed",
            character = AppearanceSlot(id = 42, name = "new-character"),
        )

        manager.replaceProfileAfterWrite(updated)

        assertEquals(updated, manager.profile.value)
        assertEquals("renamed", (manager.state.value as SessionState.SignedIn).nickname)
        assertEquals(before, auth.fetchCalls)
        manager.ensureProfile()
        assertEquals(before, auth.fetchCalls)

        val after = manager.profile.value
        assertEquals(updated, after)
    }

    @Test
    fun invalidateCurrentSessionClearsCurrentAndCachedToken() = runTest {
        val store = FakeSessionStore()
        val auth = FakeAuthApi().apply {
            loginResult = ApiResult.Success(IssuedToken("uid-token", farExpiry))
            profileResult = ApiResult.Success(profile)
        }
        val holder = SessionTokenHolder()
        val manager = SessionManager(store, auth, holder) { now }
        assertTrue(manager.signInWithUid(123456789, 123456) is ApiResult.Success)

        manager.invalidateCurrentSession()

        assertEquals(SessionState.SignedOut, manager.state.value)
        assertNull(manager.profile.value)
        assertNull(holder.token())
        assertNull(store.stored.token)
        assertNull(store.stored.cachedToken)
    }

    @Test
    fun invalidCachedTokenIsRemoved() = runTest {
        val store = FakeSessionStore(
            StoredSession(
                cachedToken = "bad-cached",
                cachedPlayerId = profile.playerId,
                cachedNickname = profile.nickname,
            ),
        )
        val auth = FakeAuthApi().apply {
            profileResult = ApiResult.Failure(ApiError(ApiErrorKind.AUTH, detail = "Invalid token"))
        }
        val manager = SessionManager(store, auth, SessionTokenHolder()) { now }

        val result = manager.signInWithCachedToken()

        assertTrue(result is ApiResult.Failure)
        assertNull(store.stored.cachedToken)
        assertNull(manager.cachedAccount.value)
        assertNull(store.stored.token)
    }

    @Test
    fun restoreRenewsUnknownExpiry() = runTest {
        val renewedExpiry = now + 8 * TokenPolicy.DAY_MS
        val store = FakeSessionStore(
            StoredSession(
                token = "stored-token",
                cachedToken = "stored-token",
            ),
        )
        val auth = FakeAuthApi().apply {
            profileResult = ApiResult.Success(profile)
            renewResult = ApiResult.Success(renewedExpiry)
        }
        val manager = SessionManager(store, auth, SessionTokenHolder()) { now }

        val result = manager.restore()

        assertTrue(result is RestoreResult.Restored)
        assertEquals(1, auth.renewCalls)
        assertEquals(renewedExpiry, store.stored.expireAtMs)
        assertEquals(renewedExpiry, store.stored.cachedExpireAtMs)
        assertEquals(renewedExpiry, (manager.state.value as SessionState.SignedIn).expireAtMs)
    }

    @Test
    fun transientRenewalFailureStillRestoresToken() = runTest {
        val store = FakeSessionStore(
            StoredSession(token = "stored-token", cachedToken = "stored-token"),
        )
        val auth = FakeAuthApi().apply {
            profileResult = ApiResult.Success(profile)
            renewResult = ApiResult.Failure(ApiError(ApiErrorKind.NETWORK, detail = "timeout"))
        }
        val manager = SessionManager(store, auth, SessionTokenHolder()) { now }

        val result = manager.restore()

        assertTrue(result is RestoreResult.Restored)
        assertEquals(1, auth.renewCalls)
        assertNull(store.stored.expireAtMs)
        assertTrue(manager.state.value is SessionState.SignedIn)
    }

    @Test
    fun renewalAuthFailureInvalidatesSession() = runTest {
        val store = FakeSessionStore(
            StoredSession(token = "stored-token", cachedToken = "stored-token"),
        )
        val auth = FakeAuthApi().apply {
            profileResult = ApiResult.Success(profile)
            renewResult = ApiResult.Failure(
                ApiError(ApiErrorKind.AUTH, code = 10003, serverMessage = "Invalid token"),
            )
        }
        val holder = SessionTokenHolder()
        val manager = SessionManager(store, auth, holder) { now }

        val result = manager.restore()

        assertTrue(result is RestoreResult.Failed)
        assertFalse((result as RestoreResult.Failed).hasStoredToken)
        assertNull(store.stored.token)
        assertNull(store.stored.cachedToken)
        assertNull(holder.token())
        assertEquals(SessionState.SignedOut, manager.state.value)
    }

    @Test
    fun logoutClearsCurrentTokenButKeepsCachedToken() = runTest {
        val store = FakeSessionStore()
        val auth = FakeAuthApi().apply {
            loginResult = ApiResult.Success(IssuedToken("uid-token", farExpiry))
            profileResult = ApiResult.Success(profile)
        }
        val holder = SessionTokenHolder()
        val manager = SessionManager(store, auth, holder) { now }
        assertTrue(manager.signInWithUid(123456789, 123456) is ApiResult.Success)

        manager.logout()

        assertEquals(SessionState.SignedOut, manager.state.value)
        assertNull(holder.token())
        assertNull(manager.profile.value)
        assertNull(store.stored.token)
        assertEquals("uid-token", store.stored.cachedToken)
        assertNotNull(manager.cachedAccount.value)
        assertEquals(2, store.stored.sessionVersion)
    }

    @Test
    fun forgetLocalSessionClearsCurrentAndCachedTokens() = runTest {
        val store = FakeSessionStore(
            StoredSession(
                token = "stored-token",
                cachedToken = "stored-token",
                cachedNickname = profile.nickname,
            ),
        )
        val holder = SessionTokenHolder().apply { set("stored-token") }
        val auth = FakeAuthApi()
        val manager = SessionManager(store, auth, holder) { now }
        store.stored = store.stored.copy(sessionVersion = 3)

        manager.forgetLocalSession()

        assertEquals(SessionState.SignedOut, manager.state.value)
        assertNull(holder.token())
        assertNull(store.stored.token)
        assertNull(store.stored.cachedToken)
        assertNull(manager.cachedAccount.value)
        assertEquals(4, store.stored.sessionVersion)
    }

    /** Round-trip the real preference keys without an Android context or a real credential. */
    @Test
    fun touchChoiceKeysRoundTripAndAreRemovedWithTheCurrentSession() = runTest {
        val prefs = object : DataStore<Preferences> {
            override val data = MutableStateFlow(emptyPreferences())
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences) =
                transform(data.value).also { data.value = it }
        }
        val store = DataStoreSessionStore(prefs)
        val signedIn = StoredSession(token = "local", cachedToken = "local", touchUid = 8, touchBackend = "ROOT")
        store.write(signedIn)
        assertEquals(signedIn, DataStoreSessionStore(prefs).read())
        val signedOut = signedIn.withoutCurrent()
        store.write(signedOut)
        assertEquals(signedOut, DataStoreSessionStore(prefs).read())
        assertFalse(prefs.data.value.asMap().keys.any { it.name.startsWith("touch_") })
    }

    /** A successful restore keeps only a provider choice, and only for the original signed-in UID. */
    @Test
    fun touchChoiceSurvivesColdRestoreButNotLogoutOrAnAccountChange() = runTest {
        val store = FakeSessionStore(StoredSession(token = "local", cachedToken = "local", expireAtMs = farExpiry))
        val auth = FakeAuthApi().apply { profileResult = ApiResult.Success(profile) }
        /** Simulate a fresh process restoring the same local record. */
        suspend fun restored() = SessionManager(store, auth, SessionTokenHolder()) { now }.also { it.restore() }
        val first = restored()
        val owner = requireNotNull(first.clickOwner())
        assertNull(first.touchMode(owner))
        assertTrue(first.setTouchMode(owner, TouchMode.SHIZUKU))
        val next = restored()
        assertEquals(TouchMode.SHIZUKU, next.touchMode(requireNotNull(next.clickOwner())))
        auth.profileResult = ApiResult.Success(profile.copy(id = 2))
        val other = restored()
        assertNull(other.touchMode(requireNotNull(other.clickOwner())))
        assertFalse(other.setTouchMode(owner, TouchMode.ROOT))
        other.logout()
        assertNull(store.stored.touchUid)
        assertNull(store.stored.touchBackend)
        assertEquals("local", store.stored.cachedToken)
    }

    /** No valid backend is inferred from a partial or unknown legacy preference. */
    @Test
    fun incompleteTouchPreferenceNeverDefaultsToAnotherProvider() = runTest {
        val store = FakeSessionStore(StoredSession(token = "local", expireAtMs = farExpiry))
        val auth = FakeAuthApi().apply { profileResult = ApiResult.Success(profile) }
        val session = SessionManager(store, auth, SessionTokenHolder()) { now }
        session.restore()
        val owner = requireNotNull(session.clickOwner())
        store.stored = store.stored.copy(touchBackend = "ROOT")
        assertNull(session.touchMode(owner))
        store.stored = store.stored.copy(touchUid = owner.uid, touchBackend = "unknown")
        assertNull(session.touchMode(owner))
        store.stored = store.stored.copy(touchBackend = null)
        assertNull(session.touchMode(owner))
    }

    /** A new login and an invalid credential must never inherit an earlier input decision. */
    @Test
    fun staleTouchCallbacksCannotReenableTheSameUidAfterLogin() = runTest {
        val store = FakeSessionStore(StoredSession(token = "local", cachedToken = "local", expireAtMs = farExpiry))
        val auth = FakeAuthApi().apply { profileResult = ApiResult.Success(profile) }
        val session = SessionManager(store, auth, SessionTokenHolder()) { now }
        session.restore()
        val before = requireNotNull(session.clickOwner())
        assertTrue(session.setTouchMode(before, TouchMode.ROOT))
        session.signInWithCachedToken()
        val after = requireNotNull(session.clickOwner())
        assertFalse(session.setTouchMode(before, TouchMode.SHIZUKU))
        assertNull(session.touchMode(after))
        assertTrue(session.setTouchMode(after, TouchMode.ROOT))
        session.invalidateCurrentSession()
        assertNull(store.stored.touchBackend)
        assertNull(store.stored.touchUid)
        assertNull(session.touchMode(after))
    }

    @Test
    fun currentTokenOnlyExposedWhileSignedIn() = runTest {
        val store = FakeSessionStore(
            StoredSession(
                token = "stored-token",
                cachedToken = "stored-token",
                expireAtMs = farExpiry,
            ),
        )
        val auth = FakeAuthApi().apply { profileResult = ApiResult.Success(profile) }
        val session = SessionManager(store, auth, SessionTokenHolder()) { now }

        assertNull(session.currentToken())
        session.restore()
        assertEquals("stored-token", session.currentToken())
        session.logout()
        assertNull(session.currentToken())
    }

    @Test
    fun syncProfileSilentlyThrottlesRapidCallsWithinThreeMinutes() = runTest {
        var clockMs = now
        val store = FakeSessionStore(StoredSession(token = "stored-token", cachedToken = "stored-token", expireAtMs = farExpiry))
        val auth = FakeAuthApi().apply { profileResult = ApiResult.Success(profile) }
        val session = SessionManager(store, auth, SessionTokenHolder()) { clockMs }

        assertTrue(session.restore() is RestoreResult.Restored)
        assertEquals(1, auth.fetchCalls)
        assertEquals(SessionManager.PROFILE_FRESH_MS, session.nextSilentSyncDelayMs())

        // Rapid repeated triggers (e.g. lock/unlock bursts) within 3 minutes send 0 requests.
        repeat(10) {
            clockMs += 10_000L
            assertFalse(session.syncProfileSilently())
        }
        assertEquals(1, auth.fetchCalls)
        assertTrue(session.nextSilentSyncDelayMs() > 0L)

        // Advancing past 3 minutes allows exactly one silent refresh and resets the 3-minute window.
        clockMs = now + SessionManager.PROFILE_FRESH_MS
        assertEquals(0L, session.nextSilentSyncDelayMs())
        val updated = profile.copy(leftTreasureChest = clockMs + 1_800_000L)
        auth.profileResult = ApiResult.Success(updated)
        assertTrue(session.syncProfileSilently())
        assertEquals(2, auth.fetchCalls)
        assertEquals(updated.leftTreasureChest, session.profile.value?.leftTreasureChest)
        assertEquals(SessionManager.PROFILE_FRESH_MS, session.nextSilentSyncDelayMs())
        assertFalse(session.syncProfileSilently())
        assertEquals(2, auth.fetchCalls)
    }

    @Test
    fun syncProfileSilentlyBacksOffOnFailuresAndRateLimitsAndResetsOnRelogin() = runTest {
        var clockMs = now
        val store = FakeSessionStore(StoredSession(token = "stored-token", cachedToken = "stored-token", expireAtMs = farExpiry))
        val auth = FakeAuthApi().apply { profileResult = ApiResult.Success(profile) }
        val session = SessionManager(store, auth, SessionTokenHolder()) { clockMs }
        assertTrue(session.restore() is RestoreResult.Restored)

        // Ordinary network failure backs off 2 minutes.
        clockMs += SessionManager.PROFILE_FRESH_MS
        auth.profileResult = ApiResult.Failure(ApiError(ApiErrorKind.NETWORK, detail = "offline"))
        assertFalse(session.syncProfileSilently())
        assertEquals(2, auth.fetchCalls)
        assertEquals(SessionManager.SILENT_FAILURE_BACKOFF_MS, session.nextSilentSyncDelayMs())
        clockMs += SessionManager.SILENT_FAILURE_BACKOFF_MS - 1_000L
        assertFalse(session.syncProfileSilently())
        assertEquals(2, auth.fetchCalls)

        // Rate limit (10007) backs off 10 minutes.
        clockMs += 1_000L
        auth.profileResult = ApiResult.Failure(ApiError(ApiErrorKind.RATE_LIMITED, code = ApiCodes.RATE_LIMITED))
        assertFalse(session.syncProfileSilently())
        assertEquals(3, auth.fetchCalls)
        assertEquals(SessionManager.SILENT_RATE_LIMIT_BACKOFF_MS, session.nextSilentSyncDelayMs())
        clockMs += SessionManager.PROFILE_FRESH_MS
        assertFalse(session.syncProfileSilently())
        assertEquals(3, auth.fetchCalls)

        // Logout clears backoff; re-login starts with a clean 3-minute window.
        session.logout()
        auth.profileResult = ApiResult.Success(profile)
        assertTrue(session.signInWithCachedToken() is ApiResult.Success)
        assertEquals(SessionManager.PROFILE_FRESH_MS, session.nextSilentSyncDelayMs())
    }

    @Test
    fun chestOpenAndForcedEnsureProfileResetSilentSyncWindow() = runTest {
        var clockMs = now
        val store = FakeSessionStore(StoredSession(token = "stored-token", cachedToken = "stored-token", expireAtMs = farExpiry))
        val auth = FakeAuthApi().apply { profileResult = ApiResult.Success(profile.copy(totalClickCount = 5_000L)) }
        val session = SessionManager(store, auth, SessionTokenHolder()) { clockMs }
        assertTrue(session.restore() is RestoreResult.Restored)
        val owner = requireNotNull(session.clickOwner())

        // 5 seconds before 3-minute window expires, opening one chest resets the full 3-minute window.
        clockMs += SessionManager.PROFILE_FRESH_MS - 5_000L
        assertEquals(5_000L, session.nextSilentSyncDelayMs())
        session.applyChestOpen(owner, gross = 5_000L, clickConsume = 1_000L, leftNextTimeMs = clockMs + 1_800_000L, rightNextTimeMs = null)
        assertEquals(SessionManager.PROFILE_FRESH_MS, session.nextSilentSyncDelayMs())
        clockMs += 5_000L
        assertFalse(session.syncProfileSilently())
        assertEquals(1, auth.fetchCalls)

        // Dual-slot chest open also refreshes the profile snapshot freshness.
        clockMs += SessionManager.PROFILE_FRESH_MS - 1_000L
        session.applyChestOpen(
            owner,
            gross = 5_000L,
            clickConsume = 1_000L,
            leftNextTimeMs = clockMs + 1_800_000L,
            rightNextTimeMs = clockMs + 1_800_000L,
        )
        assertEquals(SessionManager.PROFILE_FRESH_MS, session.nextSilentSyncDelayMs())

        // Forced ensureProfile (e.g. after 70004/70006 resync) resets the full 3-minute window.
        clockMs += SessionManager.PROFILE_FRESH_MS - 5_000L
        assertTrue(session.ensureProfile(force = true) is ApiResult.Success)
        assertEquals(2, auth.fetchCalls)
        assertEquals(SessionManager.PROFILE_FRESH_MS, session.nextSilentSyncDelayMs())
        clockMs += 5_000L
        assertFalse(session.syncProfileSilently())
        assertEquals(2, auth.fetchCalls)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun clickSyncPiggybacksSilentProfileSyncOnlyWhenStale() = runTest {
        var clockMs = now
        val store = FakeSessionStore(StoredSession(token = "stored-token", cachedToken = "stored-token", expireAtMs = farExpiry))
        val auth = FakeAuthApi().apply { profileResult = ApiResult.Success(profile.copy(totalClickCount = 2_000L)) }
        val session = SessionManager(store, auth, SessionTokenHolder()) { clockMs }
        assertTrue(session.restore() is RestoreResult.Restored)
        assertEquals(1, auth.fetchCalls)

        val prefs = object : DataStore<Preferences> {
            override val data = MutableStateFlow(emptyPreferences())
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences) =
                transform(data.value).also { data.value = it }
        }
        var reports = 0
        val clicks = ClickSync(session, ClickStore(prefs), WriteGate()) {
            flowOf(ClickLink { reports++; ApiResult.Success(Unit) })
        }
        val signals = MutableSharedFlow<TouchSignal>(extraBufferCapacity = 8)
        val runner = launch { clicks.run(requireNotNull(session.clickOwner()), TouchMode.WINDOW, signals) }
        runCurrent()

        signals.tryEmit(TouchSignal.Ready)
        signals.tryEmit(TouchSignal.Down)
        runCurrent()
        assertEquals(1, reports)
        assertEquals(1, auth.fetchCalls)

        // Advance wall clock past 3 minutes and send another click report -> piggybacks one profile sync.
        clockMs += SessionManager.PROFILE_FRESH_MS
        signals.tryEmit(TouchSignal.Down)
        advanceTimeBy(30_000L)
        runCurrent()
        assertEquals(2, reports)
        assertEquals(2, auth.fetchCalls)

        // Next click report 30 seconds later is still inside the 3-minute cooldown -> no extra fetch.
        clockMs += 30_000L
        signals.tryEmit(TouchSignal.Down)
        advanceTimeBy(30_000L)
        runCurrent()
        assertEquals(3, reports)
        assertEquals(2, auth.fetchCalls)

        runner.cancel()
    }

    private class FakeSessionStore(
        var stored: StoredSession = StoredSession(),
    ) : SessionStore {
        override suspend fun read(): StoredSession = stored

        override suspend fun write(session: StoredSession) {
            stored = session
        }
    }

    private class FakeAuthApi : AuthApi {
        var uidCodeResult: ApiResult<Unit> = ApiResult.Success(Unit)
        var loginResult: ApiResult<IssuedToken> = ApiResult.Failure(
            ApiError(ApiErrorKind.LOCAL, detail = "login result not configured"),
        )
        var profileResult: ApiResult<UserProfile> = ApiResult.Failure(
            ApiError(ApiErrorKind.LOCAL, detail = "profile result not configured"),
        )
        var renewResult: ApiResult<Long?> = ApiResult.Success(null)

        var fetchCalls = 0
        var renewCalls = 0
        val fetchTokens = mutableListOf<String>()
        val loginRequests = mutableListOf<Pair<Long, Int>>()

        override suspend fun requestUidCode(playerId: Long): ApiResult<Unit> = uidCodeResult

        override suspend fun loginWithUid(playerId: Long, code: Int): ApiResult<IssuedToken> {
            loginRequests += playerId to code
            return loginResult
        }

        override suspend fun fetchProfile(token: String): ApiResult<UserProfile> {
            fetchCalls++
            fetchTokens += token
            return profileResult
        }

        override suspend fun renewToken(token: String): ApiResult<Long?> {
            renewCalls++
            return renewResult
        }
    }
}
