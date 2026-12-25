package cn.ogay.wta.feature.login

import android.content.Intent
import android.os.Bundle
import android.widget.EditText
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import cn.ogay.wta.R
import cn.ogay.wta.app.MainActivity
import cn.ogay.wta.app.WtaApplication
import cn.ogay.wta.app.applyExcludeFromRecents
import cn.ogay.wta.core.ui.PaperBackgroundDrawable
import cn.ogay.wta.databinding.ActivityLoginBinding
import kotlinx.coroutines.launch

/**
 * Launcher screen. Restores a saved session first, otherwise offers player-id +
 * mailbox-code login, pasted-token login and a cached-token quick login.
 */
class LoginActivity : AppCompatActivity() {
    private val viewModel: LoginViewModel by viewModels {
        val container = (application as WtaApplication).container
        LoginViewModel.Factory(container.sessionManager)
    }
    private lateinit var binding: ActivityLoginBinding
    private var navigating = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (navigateIfReady(viewModel.uiState.value)) return
        enableEdgeToEdge()
        binding = ActivityLoginBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.loginPaper.background = PaperBackgroundDrawable(this, lifecycleScope)
        binding.loginPaper.clipToOutline = true
        applyInsets()
        bindInputs()
        bindActions()

        val appSettingsStore = (application as WtaApplication).container.appSettingsStore
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    appSettingsStore.hideTaskCard.collect(::applyExcludeFromRecents)
                }
                launch {
                    viewModel.uiState.collect(::render)
                }
            }
        }
    }

    private fun applyInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.loginRoot) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime(),
            )
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        ViewCompat.requestApplyInsets(binding.loginRoot)
    }

    private fun bindInputs() {
        binding.playerIdInput.doAfterTextChanged { viewModel.updatePlayerId(it?.toString().orEmpty()) }
        binding.codeInput.doAfterTextChanged { viewModel.updateCode(it?.toString().orEmpty()) }
        binding.tokenInput.doAfterTextChanged { viewModel.updateToken(it?.toString().orEmpty()) }
        binding.methodToggle.setItems(
            listOf(
                getString(R.string.login_method_uid),
                getString(R.string.login_method_token),
            ),
            selectedIndex = 0,
        ) { index ->
            viewModel.selectMethod(if (index == 0) LoginMethod.UID else LoginMethod.TOKEN)
        }
    }

    private fun bindActions() {
        binding.sendCodeButton.setOnClickListener { viewModel.sendCode() }
        binding.uidLoginButton.setOnClickListener { viewModel.signInWithUid() }
        binding.tokenLoginButton.setOnClickListener { viewModel.signInWithToken() }
        binding.cachedLoginButton.setOnClickListener { viewModel.signInWithCachedToken() }
        binding.cachedClearButton.setOnClickListener { viewModel.forgetCachedToken() }
        binding.retryRestoreButton.setOnClickListener { viewModel.retryRestore() }
        binding.clearStoredButton.setOnClickListener { viewModel.forgetLocalSession() }
    }

    /** Reuse a live Main before inflating or revealing the login form. */
    private fun navigateIfReady(state: LoginUiState): Boolean {
        if (navigating) return true
        if (!state.navigateToMain) return false
        navigating = true
        viewModel.onNavigated()
        startActivity(
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        )
        finish()
        return true
    }

    private fun render(state: LoginUiState) {
        if (navigateIfReady(state)) return
        binding.restorePanel.isVisible = state.restoring
        binding.loginContent.isVisible = !state.restoring

        binding.methodToggle.select(if (state.method == LoginMethod.UID) 0 else 1)
        binding.uidPanel.isVisible = state.method == LoginMethod.UID
        binding.tokenPanel.isVisible = state.method == LoginMethod.TOKEN

        syncText(binding.playerIdInput, state.playerId)
        syncText(binding.codeInput, state.code)
        syncText(binding.tokenInput, state.token)

        binding.noticeText.text = state.notice.orEmpty()
        binding.noticeText.isVisible = !state.notice.isNullOrBlank()
        binding.errorText.text = state.error.orEmpty()
        binding.errorText.isVisible = !state.error.isNullOrBlank()

        val restoreError = state.restoreError
        binding.restoreErrorPanel.isVisible = restoreError != null && !state.restoring
        binding.restoreErrorText.text = restoreError.orEmpty()
        binding.clearStoredButton.isVisible = state.hasStoredSession

        binding.busyProgress.isVisible = state.busy && !state.restoring

        val cached = state.cachedAccount
        binding.cachedPanel.isVisible = cached != null && !state.restoring
        if (cached != null) {
            val nickname = cached.nickname
            val playerId = cached.playerId
            binding.cachedAccountText.text = when {
                !nickname.isNullOrBlank() && !playerId.isNullOrBlank() ->
                    getString(R.string.login_cached_account, nickname, playerId)

                !nickname.isNullOrBlank() -> nickname
                !playerId.isNullOrBlank() -> getString(R.string.login_cached_player, playerId)
                else -> getString(R.string.login_cached_unknown)
            }
            binding.cachedTokenText.text = getString(R.string.login_cached_token, cached.tokenHint)
        }

        val formEnabled = !state.restoring && !state.busy
        binding.methodToggle.isEnabled = formEnabled
        binding.playerIdInput.isEnabled = formEnabled
        binding.codeInput.isEnabled = formEnabled
        binding.tokenInput.isEnabled = formEnabled
        binding.sendCodeButton.isEnabled = formEnabled && state.cooldownSeconds == 0
        binding.uidLoginButton.isEnabled = formEnabled
        binding.tokenLoginButton.isEnabled = formEnabled
        binding.cachedLoginButton.isEnabled = formEnabled
        binding.cachedClearButton.isEnabled = formEnabled
        binding.retryRestoreButton.isEnabled = formEnabled
        binding.clearStoredButton.isEnabled = formEnabled
        binding.sendCodeButton.text = if (state.cooldownSeconds > 0) {
            getString(R.string.login_send_code_countdown, state.cooldownSeconds)
        } else {
            getString(R.string.login_send_code)
        }
    }

    private fun syncText(field: EditText, value: String) {
        if (field.text.toString() != value) {
            field.setText(value)
            field.setSelection(value.length)
        }
    }
}
