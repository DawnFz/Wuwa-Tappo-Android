package cn.ogay.wta.app

import android.animation.ValueAnimator
import android.view.animation.DecelerateInterpolator
import android.widget.TextView
import androidx.core.view.isVisible
import kotlin.math.roundToLong

/** Reverse unfinished motion from its current opacity instead of flashing back to the start. */
internal fun noticeDurationMs(show: Boolean, alpha: Float, enabled: Boolean): Long {
    if (!enabled) return 0L
    return (if (show) 200f * (1f - alpha) else 160f * alpha).roundToLong()
}

/** One interruptible paper notice with a single expiry callback shared by all main pages. */
internal class NoticeTransition(private val view: TextView) {
    private val offset = 8f * view.resources.displayMetrics.density
    private val easing = DecelerateInterpolator()
    private val timeout = Runnable { dismiss() }

    init {
        view.setOnClickListener { dismiss() }
    }

    /** A new message extends the visible interval without restarting a completed entrance. */
    fun show(message: String) {
        view.removeCallbacks(timeout)
        if (!view.isVisible) {
            view.alpha = 0f
            view.translationY = offset
        }
        view.text = message
        view.isVisible = true
        animate(show = true)
        view.postDelayed(timeout, 2_800L)
    }

    /** A manual dismissal uses the same exit as an expired message. */
    private fun dismiss() {
        view.removeCallbacks(timeout)
        if (view.isVisible) animate(show = false)
    }

    /** A stopped activity must not resume a stale animation or a pending dismissal. */
    fun finish() {
        view.removeCallbacks(timeout)
        view.animate().cancel()
        settle(show = false)
    }

    /** Cancelling a ViewPropertyAnimator also discards its previous end action. */
    private fun animate(show: Boolean) {
        val animator = view.animate()
        animator.cancel()
        val duration = noticeDurationMs(show, view.alpha, view.isAttachedToWindow && ValueAnimator.areAnimatorsEnabled())
        if (duration == 0L) return settle(show)
        animator.alpha(if (show) 1f else 0f)
            .translationY(if (show) 0f else offset)
            .setDuration(duration)
            .setInterpolator(easing)
            .withEndAction { settle(show) }
            .start()
    }

    /** Reset both properties even when motion was bypassed or interrupted. */
    private fun settle(show: Boolean) {
        view.isVisible = show
        view.alpha = 1f
        view.translationY = 0f
    }
}
