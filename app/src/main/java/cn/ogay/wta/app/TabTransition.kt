package cn.ogay.wta.app

import android.animation.ValueAnimator
import android.view.View
import android.view.animation.DecelerateInterpolator

/** Only a user switch has a source tab; initial, restored and overlay selections have none. */
internal fun tabEntryDp(from: Int?, to: Int, rtl: Boolean, enabled: Boolean): Float {
    if (from == null || from == to || !enabled) return 0f
    return if ((to > from) != rtl) 10f else -10f
}

/** Animate only the incoming root; navigation and the paper sheet remain stationary. */
internal class TabTransition {
    private val easing = DecelerateInterpolator()
    private var entering: View? = null

    /** Start immediately without a posted callback that could run after a second selection. */
    fun enter(page: View, from: Int?, to: Int, rtl: Boolean) {
        val offset = tabEntryDp(from, to, rtl, page.isAttachedToWindow && ValueAnimator.areAnimatorsEnabled())
        if (offset == 0f) return
        entering = page
        page.translationX = offset * page.resources.displayMetrics.density
        page.alpha = 0.82f
        page.animate().translationX(0f).alpha(1f).setDuration(175L).setInterpolator(easing).start()
    }

    /** Cancellation alone leaves animated properties at the last intermediate frame. */
    fun finish() {
        val page = entering ?: return
        entering = null
        page.animate().cancel()
        page.translationX = 0f
        page.alpha = 1f
    }
}
