package cn.ogay.wta.feature.login

import cn.ogay.wta.core.data.CachedAccount
import cn.ogay.wta.core.data.RestoreResult
import cn.ogay.wta.core.data.SessionManager
import cn.ogay.wta.core.data.SessionState
import cn.ogay.wta.core.data.TokenPolicy
import cn.ogay.wta.core.network.ApiResult
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class LoginMethod {
    UID,
    TOKEN,
}

data class LoginUiState(
    val restoring: Boolean = true,
    val method: LoginMethod = LoginMethod.UID,
    val playerId: String = "",
    val code: String = "",
    val token: String = "",
    val busy: Boolean = false,
    val cooldownSeconds: Int = 0,
    val notice: String? = null,
    val error: String? = null,
    val restoreError: String? = null,
    val hasStoredSession: Boolean = false,
    val cachedAccount: CachedAccount? = null,
    val navigateToMain: Boolean = false,
)

/**
 * State holder for all three login methods. It survives configuration changes,
 * owns the resend cooldown and never exposes the stored token in UI state.
 */
class LoginViewModel(
    private val sessionManager: SessionManager,
) : ViewModel() {
    private val _uiState = MutableStateFlow(LoginUiState())
    val uiState: StateFlow<LoginUiState> = _uiState.asStateFlow()

    private var cooldownJob: Job? = null

    init {
        // An extra launcher intent can reach Login while a validated session is already live.
        if (sessionManager.state.value is SessionState.SignedIn) {
            _uiState.value = LoginUiState(restoring = false, navigateToMain = true)
        } else {
            viewModelScope.launch {
                sessionManager.cachedAccount.collect { account ->
                    _uiState.update { it.copy(cachedAccount = account) }
                }
            }
            beginRestore()
        }
    }

    fun retryRestore() {
        val state = _uiState.value
        if (state.restoring || state.busy) return
        beginRestore()
    }

    fun selectMethod(method: LoginMethod) {
        if (_uiState.value.restoring || _uiState.value.method == method) return
        _uiState.update { it.copy(method = method, error = null, notice = null) }
    }

    fun updatePlayerId(value: String) {
        _uiState.update { it.copy(playerId = value, error = null, notice = null) }
    }

    fun updateCode(value: String) {
        _uiState.update { it.copy(code = value, error = null, notice = null) }
    }

    fun updateToken(value: String) {
        _uiState.update { it.copy(token = value, error = null, notice = null) }
    }

    fun sendCode() {
        val state = _uiState.value
        if (state.restoring || state.busy || state.cooldownSeconds > 0) return
        val playerId = parsePlayerId(state.playerId)
        if (playerId == null) {
            _uiState.update { it.copy(error = ERROR_PLAYER_ID) }
            return
        }

        _uiState.update { it.copy(busy = true, error = null, notice = null) }
        launchAction {
            when (val result = sessionManager.requestUidCode(playerId)) {
                is ApiResult.Failure -> {
                    _uiState.update { it.copy(busy = false, error = result.error.displayText()) }
                }

                is ApiResult.Success -> {
                    _uiState.update { it.copy(busy = false, notice = NOTICE_CODE_SENT) }
                    startCooldown()
                }
            }
        }
    }

    fun signInWithUid() {
        val state = _uiState.value
        if (state.restoring || state.busy) return
        val playerId = parsePlayerId(state.playerId)
        if (playerId == null) {
            _uiState.update { it.copy(error = ERROR_PLAYER_ID) }
            return
        }
        val codeText = state.code.trim()
        if (!SIX_DIGITS.matches(codeText)) {
            _uiState.update { it.copy(error = ERROR_CODE) }
            return
        }

        _uiState.update { it.copy(busy = true, error = null, notice = null) }
        launchAction {
            when (val result = sessionManager.signInWithUid(playerId, codeText.toInt())) {
                is ApiResult.Failure -> {
                    _uiState.update { it.copy(busy = false, error = result.error.displayText()) }
                }

                is ApiResult.Success -> {
                    _uiState.update { it.copy(busy = false, navigateToMain = true) }
                }
            }
        }
    }

    fun signInWithToken() {
        val state = _uiState.value
        if (state.restoring || state.busy) return
        val token = try {
            TokenPolicy.normalizeToken(state.token)
        } catch (error: IllegalArgumentException) {
            _uiState.update { it.copy(error = error.message ?: ERROR_TOKEN) }
            return
        }

        _uiState.update { it.copy(busy = true, error = null, notice = null) }
        launchAction {
            when (val result = sessionManager.signInWithToken(token)) {
                is ApiResult.Failure -> {
                    _uiState.update { it.copy(busy = false, error = result.error.displayText()) }
                }

                is ApiResult.Success -> {
                    _uiState.update { it.copy(busy = false, navigateToMain = true) }
                }
            }
        }
    }

    fun signInWithCachedToken() {
        val state = _uiState.value
        if (state.restoring || state.busy || state.cachedAccount == null) return
        _uiState.update { it.copy(busy = true, error = null, notice = null) }
        launchAction {
            when (val result = sessionManager.signInWithCachedToken()) {
                is ApiResult.Failure -> {
                    _uiState.update { it.copy(busy = false, error = result.error.displayText()) }
                }

                is ApiResult.Success -> {
                    _uiState.update { it.copy(busy = false, navigateToMain = true) }
                }
            }
        }
    }

    fun forgetCachedToken() {
        val state = _uiState.value
        if (state.restoring || state.busy) return
        _uiState.update { it.copy(busy = true, error = null, notice = null) }
        launchAction {
            sessionManager.forgetCachedToken()
            _uiState.update {
                it.copy(busy = false, notice = NOTICE_CACHE_CLEARED)
            }
        }
    }

    fun forgetLocalSession() {
        val state = _uiState.value
        if (state.restoring || state.busy) return
        _uiState.update { it.copy(busy = true, error = null, notice = null) }
        launchAction {
            sessionManager.forgetLocalSession()
            _uiState.update {
                it.copy(
                    busy = false,
                    hasStoredSession = false,
                    restoreError = null,
                    notice = NOTICE_LOCAL_SESSION_CLEARED,
                )
            }
        }
    }

    fun onNavigated() {
        _uiState.update { it.copy(navigateToMain = false) }
    }

    private fun beginRestore() {
        _uiState.update {
            it.copy(
                restoring = true,
                busy = false,
                error = null,
                notice = null,
                restoreError = null,
                navigateToMain = false,
            )
        }
        viewModelScope.launch {
            try {
                when (val result = sessionManager.restore()) {
                    RestoreResult.NoSession -> {
                        _uiState.update {
                            it.copy(restoring = false, hasStoredSession = false)
                        }
                    }

                    is RestoreResult.Restored -> {
                        _uiState.update {
                            it.copy(
                                restoring = false,
                                hasStoredSession = true,
                                navigateToMain = true,
                            )
                        }
                    }

                    is RestoreResult.Failed -> {
                        if (result.error.isAuthFailure) {
                            _uiState.update {
                                it.copy(
                                    restoring = false,
                                    hasStoredSession = false,
                                    restoreError = null,
                                    error = result.error.displayText(),
                                )
                            }
                        } else {
                            _uiState.update {
                                it.copy(
                                    restoring = false,
                                    hasStoredSession = result.hasStoredToken,
                                    restoreError = result.error.displayText(),
                                    error = null,
                                )
                            }
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                _uiState.update {
                    it.copy(
                        restoring = false,
                        restoreError = ERROR_GENERIC,
                    )
                }
            }
        }
    }

    private fun launchAction(block: suspend () -> Unit) {
        viewModelScope.launch {
            try {
                block()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                _uiState.update { it.copy(busy = false, error = ERROR_GENERIC) }
            }
        }
    }

    private fun startCooldown() {
        cooldownJob?.cancel()
        _uiState.update { it.copy(cooldownSeconds = CODE_RESEND_SECONDS) }
        cooldownJob = viewModelScope.launch {
            while (_uiState.value.cooldownSeconds > 0) {
                delay(1_000L)
                _uiState.update {
                    it.copy(cooldownSeconds = (it.cooldownSeconds - 1).coerceAtLeast(0))
                }
            }
        }
    }

    private fun parsePlayerId(raw: String): Long? =
        raw.trim().toLongOrNull()?.takeIf { it > 0L }

    class Factory(
        private val sessionManager: SessionManager,
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            require(modelClass.isAssignableFrom(LoginViewModel::class.java))
            return LoginViewModel(sessionManager) as T
        }
    }

    private companion object {
        val SIX_DIGITS = Regex("^[0-9]{6}$")
        const val CODE_RESEND_SECONDS = 60
        const val ERROR_PLAYER_ID = "请输入正确的玩家 ID"
        const val ERROR_CODE = "请输入 6 位验证码"
        const val ERROR_TOKEN = "请输入 Token"
        const val ERROR_GENERIC = "操作失败，请重试"
        const val NOTICE_CODE_SENT = "验证码已发送，请前往游戏内邮箱查收。"
        const val NOTICE_CACHE_CLEARED = "已清除缓存 Token"
        const val NOTICE_LOCAL_SESSION_CLEARED = "已清除本地登录信息"
    }
}
