package cn.ogay.wta.feature.settings

import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import cn.ogay.wta.R
import cn.ogay.wta.app.AppContainer
import cn.ogay.wta.core.data.ClickStatus
import cn.ogay.wta.core.data.clickBaseline
import cn.ogay.wta.core.model.UserProfile
import cn.ogay.wta.databinding.PageSettingsBinding
import cn.ogay.wta.feature.common.TappoConfirmDialog
import cn.ogay.wta.feature.common.observeVisiblePage
import cn.ogay.wta.input.TouchBinding
import cn.ogay.wta.input.TouchCounting
import cn.ogay.wta.input.TouchMode
import cn.ogay.wta.input.TouchSignal
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine

/** The task owns the live reader. Persisted UI choices never stand in for a manager grant. */
internal class TouchSettings(
    private val activity: AppCompatActivity,
    private val page: PageSettingsBinding,
    private val container: AppContainer,
    visible: Flow<Boolean>,
    private val notice: (String) -> Unit,
) {
    private val panel = page.settingsTouch
    private val dialog = TappoConfirmDialog(activity)
    private val counting by activity.viewModels<TouchCounting> {
        val app = activity.applicationContext
        val screen = container.screen
        val window = container.windowTouches
        viewModelFactory {
            initializer {
                TouchCounting(container.sessionManager, container.clicks) { mode, interactive ->
                    when (mode) {
                        TouchMode.WINDOW -> window.signals(screen.unlocked, screen::isUnlocked)
                        TouchMode.SHIZUKU, TouchMode.ROOT ->
                            TouchBinding(app, mode, interactive).signals(screen.unlocked, screen::isUnlocked)
                    }
                }
            }
        }
    }

    /** Invoked only from a resumed, signed-in activity, even if Settings was never opened. */
    fun restore() = counting.restore()

    init {
        panel.touchShizuku.setOnClickListener { confirm(TouchMode.SHIZUKU) }
        panel.touchRoot.setOnClickListener { confirm(TouchMode.ROOT) }
        panel.touchWindow.setOnClickListener { confirm(TouchMode.WINDOW) }
        panel.touchStop.setOnClickListener { counting.stop() }
        activity.observeVisiblePage(visible) {
            try {
                combine(container.sessionManager.profile, container.clicks.state, counting.remembered, ::Triple)
                    .collect { (profile, state, saved) ->
                        render(profile, if (profile?.id == state.uid) state else ClickStatus(), saved)
                    }
            } finally {
                dialog.dismiss()
            }
        }
    }

    /** Explain coverage and server writes before activating any source, including the ordinary overlay. */
    private fun confirm(mode: TouchMode) {
        val session = container.sessionManager
        val owner = session.clickOwner()
        if (owner == null || clickBaseline(session.profile.value?.totalClickCount) == null) {
            notice(activity.getString(R.string.touch_need_profile))
            return
        }
        val explanation = when (mode) {
            TouchMode.WINDOW -> R.string.touch_window_explanation
            TouchMode.ROOT -> R.string.touch_root_explanation
            TouchMode.SHIZUKU -> R.string.touch_shizuku_explanation
        }
        dialog.show(
            title = activity.getString(R.string.touch_confirm_title, mode.label),
            message = activity.getString(R.string.touch_confirm_body, activity.getString(explanation)),
            confirmLabel = activity.getString(R.string.touch_confirm),
        ) {
            if (page.root.isVisible) counting.enable(owner, mode)
        }
    }

    /** Only the two counter labels update per gesture; the rest of the settings controls stay in place. */
    private fun render(profile: UserProfile?, state: ClickStatus, saved: TouchMode?) {
        page.settingsAccountClicks.text = if (profile == null) "" else activity.getString(
            R.string.settings_account_clicks,
            state.gross(profile)?.coerceAtLeast(0L)?.toString() ?: "—",
            state.balance(profile)?.toString() ?: "—",
        )
        val mode = state.mode
        panel.touchChoices.isVisible = mode == null
        panel.touchWindow.isVisible = mode == null
        panel.touchStop.isVisible = mode != null || saved != null
        val status = when {
            mode == null && saved != null -> R.string.touch_saved
            mode == null -> R.string.touch_off
            mode == TouchMode.WINDOW && state.phase != TouchSignal.Ready -> R.string.touch_window_waiting
            mode == TouchMode.ROOT && state.phase == null -> R.string.touch_root_starting
            state.phase == null -> R.string.touch_starting
            state.phase == TouchSignal.Paused -> R.string.touch_paused
            state.syncPaused -> R.string.touch_sync_paused
            !state.online -> R.string.touch_offline
            else -> R.string.touch_active
        }
        val heading = activity.getString(status, (mode ?: saved)?.label.orEmpty())
        if (panel.touchStatus.text != heading) panel.touchStatus.text = heading
        val totals = state.totals
        panel.touchDetails.text = buildList {
            if (totals != null && totals.pending > 0) {
                add(activity.getString(R.string.touch_pending, totals.pending))
                if (mode == null) add(activity.getString(R.string.touch_next))
                if (!totals.canReport && !state.reporting) add(activity.getString(R.string.touch_uncertain))
            }
            state.issue?.let { reason ->
                add(if (mode == null) reason else activity.getString(R.string.touch_sync_issue, reason))
            }
            if (state.syncPaused) add(activity.getString(R.string.touch_resume_sync))
            if (mode == TouchMode.WINDOW) add(activity.getString(R.string.touch_window_note))
            if (isEmpty()) add(activity.getString(R.string.touch_description))
        }.joinToString("\n")
    }
}
