package cn.ogay.wta.feature.login

import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import cn.ogay.wta.core.data.AuthApi
import cn.ogay.wta.core.data.IssuedToken
import cn.ogay.wta.core.data.RestoreResult
import cn.ogay.wta.core.data.SessionManager
import cn.ogay.wta.core.data.SessionStore
import cn.ogay.wta.core.data.SessionTokenHolder
import cn.ogay.wta.core.data.StoredSession
import cn.ogay.wta.core.data.TokenPolicy
import cn.ogay.wta.core.model.UserProfile
import cn.ogay.wta.core.network.ApiError
import cn.ogay.wta.core.network.ApiErrorKind
import cn.ogay.wta.core.network.ApiResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LoginViewModelTest {
    private val now = 1_700_000_000_000L
    private val farExpiry = now + 30 * TokenPolicy.DAY_MS
    private val profile = UserProfile(
        id = 1,
        nickname = "tester",
        playerId = "123456789",
    )

    @Test
    fun restoreWithoutSessionShowsLoginForm() = withLoginViewModel { viewModel, _, _ ->
        val state = viewModel.uiState.value
        assertFalse(state.restoring)
        assertFalse(state.hasStoredSession)
        assertFalse(state.navigateToMain)
        assertNull(state.error)
    }

    @Test
    fun restoreWithValidStoredTokenNavigatesToMain() = withLoginViewModel(
        stored = StoredSession(
            token = "stored-token",
            cachedToken = "stored-token",
            expireAtMs = farExpiry,
        ),
        auth = FakeAuthApi().apply { profileResult = ApiResult.Success(profile) },
    ) { viewModel, _, _ ->
        val state = viewModel.uiState.value
        assertFalse(state.restoring)
        assertTrue(state.navigateToMain)
        assertNotNull(state.cachedAccount)
    }

    /** A duplicate launcher entry must not revalidate a live session or briefly expose the form. */
    @Test
    fun alreadySignedInRoutesImmediatelyWithoutAnotherProfileFetch() = withLoginViewModel(
        stored = StoredSession(token = "stored-token", expireAtMs = farExpiry),
        auth = FakeAuthApi().apply { profileResult = ApiResult.Success(profile) },
        alreadySignedIn = true,
    ) { viewModel, auth, _ ->
        assertTrue(viewModel.uiState.value.navigateToMain)
        assertFalse(viewModel.uiState.value.restoring)
        assertEquals(1, auth.fetchCalls)
    }

    /** A quick-login credential left by logout is not a live session. */
    @Test
    fun cachedAccountAloneStillRequiresUserLogin() = withLoginViewModel(
        stored = StoredSession(cachedToken = "cached-only", cachedExpireAtMs = farExpiry),
    ) { viewModel, auth, _ ->
        val state = viewModel.uiState.value
        assertNotNull(state.cachedAccount)
        assertFalse(state.navigateToMain)
        assertFalse(state.restoring)
        assertEquals(0, auth.fetchCalls)
    }

    @Test
    fun sendCodeStartsCooldownOnlyForValidPlayerId() = withLoginViewModel { viewModel, auth, _ ->
        viewModel.updatePlayerId("not-a-number")
        viewModel.sendCode()
        assertEquals("请输入正确的玩家 ID", viewModel.uiState.value.error)
        assertEquals(0, auth.uidCodeCalls)

        viewModel.updatePlayerId("123456789")
        viewModel.sendCode()

        val state = viewModel.uiState.value
        assertEquals(1, auth.uidCodeCalls)
        assertEquals(60, state.cooldownSeconds)
        assertNotNull(state.notice)
        assertFalse(state.busy)
        assertNull(state.error)
    }

    @Test
    fun uidSignInValidatesCodeAndNavigatesOnSuccess() = withLoginViewModel(
        auth = FakeAuthApi().apply {
            loginResult = ApiResult.Success(IssuedToken("issued-token", farExpiry))
            profileResult = ApiResult.Success(profile)
        },
    ) { viewModel, auth, _ ->
        viewModel.updatePlayerId("123456789")
        viewModel.updateCode("12345")
        viewModel.signInWithUid()

        assertEquals("请输入 6 位验证码", viewModel.uiState.value.error)
        assertEquals(0, auth.loginRequests.size)

        viewModel.updateCode("123456")
        viewModel.signInWithUid()

        assertTrue(viewModel.uiState.value.navigateToMain)
        assertFalse(viewModel.uiState.value.busy)
        assertEquals(listOf(123456789L to 123456), auth.loginRequests)
    }

    @Test
    fun tokenSignInRejectsEmptyInputWithoutNetworkCalls() = withLoginViewModel { viewModel, auth, _ ->
        viewModel.updateToken("Bearer ")
        viewModel.signInWithToken()

        assertEquals("请输入 Token", viewModel.uiState.value.error)
        assertEquals(0, auth.fetchCalls)
    }

    @Test
    fun tokenSignInNormalizesBearerPrefixAndNavigates() = withLoginViewModel(
        auth = FakeAuthApi().apply {
            profileResult = ApiResult.Success(profile)
            renewResult = ApiResult.Success(farExpiry)
        },
    ) { viewModel, auth, _ ->
        viewModel.updateToken("Bearer pasted-token")
        viewModel.signInWithToken()

        assertTrue(viewModel.uiState.value.navigateToMain)
        assertEquals(listOf("pasted-token"), auth.fetchTokens)
    }

    private fun withLoginViewModel(
        stored: StoredSession = StoredSession(),
        auth: FakeAuthApi = FakeAuthApi(),
        alreadySignedIn: Boolean = false,
        block: suspend TestScope.(LoginViewModel, FakeAuthApi, ViewModelStore) -> Unit,
    ) = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val store = ViewModelStore()
        val viewModelStoreOwner = store
        try {
            val session = SessionManager(
                store = FakeSessionStore(stored),
                authApi = auth,
                tokenHolder = SessionTokenHolder(),
                clock = { now },
            )
            if (alreadySignedIn) assertTrue(session.restore() is RestoreResult.Restored)
            val viewModel = ViewModelProvider(
                viewModelStoreOwner,
                LoginViewModel.Factory(session),
            )[LoginViewModel::class.java]
            block(viewModel, auth, store)
        } finally {
            store.clear()
            Dispatchers.resetMain()
        }
    }

    private class FakeSessionStore(var stored: StoredSession) : SessionStore {
        override suspend fun read(): StoredSession = stored

        override suspend fun write(session: StoredSession) {
            stored = session
        }
    }

    private class FakeAuthApi : AuthApi {
        var uidCodeCalls = 0
        var loginResult: ApiResult<IssuedToken> = ApiResult.Failure(
            ApiError(
                kind = ApiErrorKind.VALIDATION,
                detail = "not configured",
            ),
        )
        var profileResult: ApiResult<UserProfile> = ApiResult.Failure(
            ApiError(
                kind = ApiErrorKind.VALIDATION,
                detail = "not configured",
            ),
        )
        var renewResult: ApiResult<Long?> = ApiResult.Success(null)
        var fetchCalls = 0
        val fetchTokens = mutableListOf<String>()
        val loginRequests = mutableListOf<Pair<Long, Int>>()

        override suspend fun requestUidCode(playerId: Long): ApiResult<Unit> {
            uidCodeCalls++
            return ApiResult.Success(Unit)
        }

        override suspend fun loginWithUid(playerId: Long, code: Int): ApiResult<IssuedToken> {
            loginRequests += playerId to code
            return loginResult
        }

        override suspend fun fetchProfile(token: String): ApiResult<UserProfile> {
            fetchCalls++
            fetchTokens += token
            return profileResult
        }

        override suspend fun renewToken(token: String): ApiResult<Long?> = renewResult
    }
}
