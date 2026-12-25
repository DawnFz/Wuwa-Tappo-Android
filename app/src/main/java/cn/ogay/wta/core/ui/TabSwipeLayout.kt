package cn.ogay.wta.core.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.animation.PathInterpolator
import android.widget.AbsSeekBar
import android.widget.EditText
import android.widget.FrameLayout
import androidx.core.view.isVisible
import kotlin.math.abs

/**
 * Hosts the main tab pages with 1:1 horizontal swipe tracking, bounded edge
 * rubber-banding, and synchronized dual-page slide + fade transitions. Only
 * registered page views are transformed; overlays like appNotice stay fixed.
 */
class TabSwipeLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : FrameLayout(context, attrs, defStyleAttr) {
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val minFlingVelocity = maxOf(
        ViewConfiguration.get(context).scaledMinimumFlingVelocity.toFloat(),
        600f * resources.displayMetrics.density,
    )
    private val edgeExclusionPx = 18f * resources.displayMetrics.density
    private val easing = PathInterpolator(0.22f, 1f, 0.36f, 1f)

    private var pages: List<View> = emptyList()
    private var onPeek: ((Int?) -> Unit)? = null
    private var onSelect: ((Int) -> Unit)? = null
    private var currentIndex = 0
    private var peekIndex: Int? = null

    private var activePointerId = MotionEvent.INVALID_POINTER_ID
    private var downX = 0f
    private var downY = 0f
    private var dragOriginX = 0f
    private var dragDx = 0f
    private var isDragging = false
    private var verticalScrollLocked = false
    private var blockedByEdge = false
    private var blockedByChild = false
    private var velocityTracker: VelocityTracker? = null

    private var settleAnimator: ValueAnimator? = null
    private var animatorCancelled = false

    fun attach(
        pageViews: List<View>,
        initialIndex: Int,
        onPeek: (Int?) -> Unit,
        onSelect: (Int) -> Unit,
    ) {
        finishAnimations()
        pages = pageViews
        this.onPeek = onPeek
        this.onSelect = onSelect
        currentIndex = if (pageViews.isEmpty()) 0 else initialIndex.coerceIn(pageViews.indices)
        resetAllPages()
    }

    fun selectPage(targetIndex: Int, animate: Boolean) {
        if (pages.isEmpty()) return
        val target = targetIndex.coerceIn(pages.indices)
        finishAnimations()
        if (target == currentIndex) {
            resetAllPages()
            return
        }
        val canAnimate = animate && isAttachedToWindow && width > 0 && ValueAnimator.areAnimatorsEnabled()
        if (!canAnimate) {
            currentIndex = target
            resetAllPages()
            onPeek?.invoke(null)
            onSelect?.invoke(target)
            return
        }
        val fromIndex = currentIndex
        val fromView = pages[fromIndex]
        val toView = pages[target]
        val rtl = layoutDirection == View.LAYOUT_DIRECTION_RTL
        val dir = tabSlideDirection(fromIndex, target, rtl)
        val incomingFromRight = dir < 0f
        fromView.clearFocus()
        onPeek?.invoke(target)
        fromView.isVisible = true
        toView.isVisible = true
        applyPairTransform(fromView, toView, 0f, width, incomingFromRight)
        currentIndex = target
        onSelect?.invoke(target)
        startSettleAnimator(
            startDx = 0f,
            endDx = dir * width.toFloat(),
            durationMs = TAB_SWITCH_DURATION_MS,
            outgoing = fromView,
            incoming = toView,
            incomingFromRight = incomingFromRight,
        )
    }

    /** Cancels active animations and settles every page cleanly at rest. */
    fun finishAnimations() {
        val hadActive = settleAnimator != null || isDragging || peekIndex != null
        settleAnimator?.let { animator ->
            animatorCancelled = true
            settleAnimator = null
            animator.cancel()
        }
        isDragging = false
        peekIndex = null
        dragDx = 0f
        if (pages.isNotEmpty()) resetAllPages()
        if (hadActive) onPeek?.invoke(null)
    }

    override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
        if (pages.size <= 1 || width <= 0) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (settleAnimator != null) finishAnimations()
                activePointerId = event.getPointerId(0)
                downX = event.x
                downY = event.y
                dragOriginX = event.x
                dragDx = 0f
                isDragging = false
                verticalScrollLocked = false
                blockedByEdge = downX < edgeExclusionPx || downX > width - edgeExclusionPx
                blockedByChild = hasHorizontalInteractiveChild(pages.getOrNull(currentIndex), downX, downY)
                resetVelocityTracker()
                velocityTracker?.addMovement(event)
                return false
            }

            MotionEvent.ACTION_MOVE -> {
                if (blockedByEdge || blockedByChild || verticalScrollLocked) return false
                val index = event.findPointerIndex(activePointerId)
                if (index < 0) return false
                val x = event.getX(index)
                val y = event.getY(index)
                val dx = x - downX
                val dy = y - downY
                if (abs(dy) > touchSlop && abs(dy) >= abs(dx)) {
                    verticalScrollLocked = true
                    return false
                }
                if (abs(dx) > touchSlop && abs(dx) > abs(dy) * HORIZONTAL_SLOPE_RATIO) {
                    isDragging = true
                    dragOriginX = x
                    dragDx = 0f
                    parent?.requestDisallowInterceptTouchEvent(true)
                    velocityTracker?.addMovement(event)
                    return true
                }
                return false
            }

            MotionEvent.ACTION_POINTER_UP -> {
                onSecondaryPointerUp(event)
                return false
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                recycleVelocityTracker()
                isDragging = false
                return false
            }
        }
        return false
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (pages.size <= 1 || width <= 0) return false
        ensureVelocityTracker().addMovement(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> return true

            MotionEvent.ACTION_MOVE -> {
                val index = event.findPointerIndex(activePointerId)
                if (index < 0) return true
                val x = event.getX(index)
                val y = event.getY(index)
                if (!isDragging) {
                    if (blockedByEdge || blockedByChild || verticalScrollLocked) return false
                    val dx = x - downX
                    val dy = y - downY
                    if (abs(dy) > touchSlop && abs(dy) >= abs(dx)) {
                        verticalScrollLocked = true
                        return false
                    }
                    if (abs(dx) > touchSlop && abs(dx) > abs(dy) * HORIZONTAL_SLOPE_RATIO) {
                        isDragging = true
                        dragOriginX = x
                        dragDx = 0f
                        parent?.requestDisallowInterceptTouchEvent(true)
                    }
                }
                if (isDragging) updateDrag(x - dragOriginX)
                return true
            }

            MotionEvent.ACTION_POINTER_UP -> {
                onSecondaryPointerUp(event)
                return true
            }

            MotionEvent.ACTION_UP -> {
                val velocityX = computeVelocityX()
                recycleVelocityTracker()
                if (isDragging) {
                    isDragging = false
                    settleAfterDrag(velocityX, canceled = false)
                } else {
                    performClick()
                }
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                recycleVelocityTracker()
                if (isDragging) {
                    isDragging = false
                    settleAfterDrag(0f, canceled = true)
                }
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean = super.performClick()

    override fun onDetachedFromWindow() {
        finishAnimations()
        recycleVelocityTracker()
        super.onDetachedFromWindow()
    }

    private fun updateDrag(rawDx: Float) {
        dragDx = rawDx
        val rtl = layoutDirection == View.LAYOUT_DIRECTION_RTL
        val target = swipeTargetIndex(currentIndex, pages.size, rawDx, rtl)
        if (target != peekIndex) {
            peekIndex?.let { old ->
                pages.getOrNull(old)?.apply {
                    translationX = 0f
                    alpha = 1f
                    isVisible = false
                }
            }
            peekIndex = target
            onPeek?.invoke(target)
            target?.let { pages[it].isVisible = true }
        }
        val currentView = pages[currentIndex]
        if (target != null) {
            val clamped = rawDx.coerceIn(-width.toFloat(), width.toFloat())
            dragDx = clamped
            applyPairTransform(currentView, pages[target], clamped, width, incomingFromRight = clamped < 0f)
        } else {
            currentView.translationX = dampEdgeDrag(rawDx, width)
            currentView.alpha = 1f
        }
    }

    private fun settleAfterDrag(velocityX: Float, canceled: Boolean) {
        val fromIndex = currentIndex
        val currentView = pages[fromIndex]
        val target = peekIndex
        val currentDx = dragDx
        val progress = swipeProgress(currentDx, width)
        if (!canceled && target != null && shouldCommitSwipe(currentDx, velocityX, width, minFlingVelocity)) {
            val incomingView = pages[target]
            val incomingFromRight = currentDx < 0f
            val endDx = if (incomingFromRight) -width.toFloat() else width.toFloat()
            currentView.clearFocus()
            currentIndex = target
            peekIndex = null
            dragDx = 0f
            onSelect?.invoke(target)
            startSettleAnimator(
                startDx = currentDx,
                endDx = endDx,
                durationMs = settleDurationMs(1f - progress),
                outgoing = currentView,
                incoming = incomingView,
                incomingFromRight = incomingFromRight,
            )
        } else if (target != null) {
            val peekView = pages[target]
            val incomingFromRight = currentDx < 0f
            peekIndex = null
            dragDx = 0f
            startSettleAnimator(
                startDx = currentDx,
                endDx = 0f,
                durationMs = settleDurationMs(progress),
                outgoing = currentView,
                incoming = peekView,
                incomingFromRight = incomingFromRight,
            )
        } else {
            val startX = currentView.translationX
            dragDx = 0f
            if (abs(startX) < 0.5f) {
                currentView.translationX = 0f
                currentView.alpha = 1f
                return
            }
            startRubberBandAnimator(currentView, startX)
        }
    }

    private fun startSettleAnimator(
        startDx: Float,
        endDx: Float,
        durationMs: Long,
        outgoing: View,
        incoming: View,
        incomingFromRight: Boolean,
    ) {
        animatorCancelled = false
        val w = width
        val animator = ValueAnimator.ofFloat(startDx, endDx).apply {
            duration = durationMs
            interpolator = easing
            addUpdateListener { anim ->
                applyPairTransform(outgoing, incoming, anim.animatedValue as Float, w, incomingFromRight)
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (animatorCancelled) return
                    settleAnimator = null
                    resetAllPages()
                    onPeek?.invoke(null)
                }
            })
        }
        settleAnimator = animator
        animator.start()
    }

    private fun startRubberBandAnimator(view: View, startX: Float) {
        animatorCancelled = false
        val animator = ValueAnimator.ofFloat(startX, 0f).apply {
            duration = RUBBER_BAND_DURATION_MS
            interpolator = easing
            addUpdateListener { anim ->
                view.translationX = anim.animatedValue as Float
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (animatorCancelled) return
                    settleAnimator = null
                    view.translationX = 0f
                    view.alpha = 1f
                }
            })
        }
        settleAnimator = animator
        animator.start()
    }

    private fun applyPairTransform(
        outgoing: View,
        incoming: View,
        dx: Float,
        widthPx: Int,
        incomingFromRight: Boolean,
    ) {
        val progress = swipeProgress(dx, widthPx)
        outgoing.translationX = dx
        outgoing.alpha = swipeOutgoingAlpha(progress)
        incoming.translationX = swipeIncomingTranslationX(dx, widthPx, incomingFromRight)
        incoming.alpha = swipeIncomingAlpha(progress)
    }

    private fun resetAllPages() {
        pages.forEachIndexed { index, view ->
            view.translationX = 0f
            view.alpha = 1f
            view.isVisible = index == currentIndex
        }
    }

    private fun hasHorizontalInteractiveChild(root: View?, x: Float, y: Float): Boolean {
        if (root == null || !root.isVisible) return false
        if (root is AbsSeekBar) return true
        if (root is EditText && root.hasFocus()) return true
        if (root.canScrollHorizontally(-1) || root.canScrollHorizontally(1)) return true
        if (root is ViewGroup) {
            for (i in root.childCount - 1 downTo 0) {
                val child = root.getChildAt(i)
                if (!child.isVisible) continue
                val childX = x + root.scrollX - child.left - child.translationX
                val childY = y + root.scrollY - child.top - child.translationY
                if (childX >= 0f && childX < child.width && childY >= 0f && childY < child.height) {
                    if (hasHorizontalInteractiveChild(child, childX, childY)) return true
                }
            }
        }
        return false
    }

    private fun onSecondaryPointerUp(event: MotionEvent) {
        val actionIndex = event.actionIndex
        if (event.getPointerId(actionIndex) != activePointerId) return
        val nextIndex = if (actionIndex == 0) 1 else 0
        if (nextIndex >= event.pointerCount) return
        activePointerId = event.getPointerId(nextIndex)
        val x = event.getX(nextIndex)
        val y = event.getY(nextIndex)
        if (isDragging) {
            dragOriginX = x - dragDx
        } else {
            downX = x
            downY = y
        }
    }

    private fun ensureVelocityTracker(): VelocityTracker =
        velocityTracker ?: VelocityTracker.obtain().also { velocityTracker = it }

    private fun resetVelocityTracker() {
        velocityTracker?.clear() ?: run { velocityTracker = VelocityTracker.obtain() }
    }

    private fun computeVelocityX(): Float {
        val tracker = velocityTracker ?: return 0f
        tracker.computeCurrentVelocity(1000)
        return if (activePointerId == MotionEvent.INVALID_POINTER_ID) 0f else tracker.getXVelocity(activePointerId)
    }

    private fun recycleVelocityTracker() {
        velocityTracker?.recycle()
        velocityTracker = null
    }

    private companion object {
        const val HORIZONTAL_SLOPE_RATIO = 1.35f
        const val TAB_SWITCH_DURATION_MS = 240L
        const val RUBBER_BAND_DURATION_MS = 180L
    }
}
