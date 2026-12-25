package cn.ogay.wta.overlay

import android.content.ComponentCallbacks
import android.content.Context
import android.content.ContextWrapper
import android.hardware.display.DisplayManager
import android.hardware.input.InputManager
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Display
import android.view.View
import android.view.WindowManager
import androidx.annotation.MainThread
import cn.ogay.wta.app.AppContainer
import cn.ogay.wta.core.model.PetOverlayConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Application-owned windows. They have no foreground service and live only as long as this process. */
internal class PetOverlays(private val app: Context, private val container: AppContainer) {
    private val self = Slot(::PetOverlay)
    private val members = Slot(::RoomPetOverlay)
    private val systemOpacityLimit by lazy {
        app.getSystemService(InputManager::class.java)?.maximumObscuringOpacityForTouch
            ?.takeIf { it.isFinite() } ?: 0.8f
    }

    /** Use the same device limit for the settings preview and the single pass-through window. */
    fun selfOpacity(config: PetOverlayConfig): Float = config.selfWindowOpacity(systemOpacityLimit)

    /** A single owner handles repeated requests from the settings page, boot and activity resume. */
    @MainThread fun showSelf(): Boolean = self.show()

    /** The enable preference is persisted by the settings controller before releasing the window. */
    @MainThread fun stopSelf() = self.stop()

    /** Never create a member window context just to check whether we are in a room. */
    @MainThread fun showMembers() {
        if (container.roomManager.state.value.roomNo != null) members.show()
    }

    /** Keep an independent lifetime for each set of windows, without holding an Activity context. */
    private inner class Slot(private val create: (Context, AppContainer, () -> Unit) -> OverlayOwner) {
        private var owner: OverlayOwner? = null

        /** A window context provides the correct display metrics and configuration callbacks on API 31+. */
        fun show(): Boolean {
            if (!Settings.canDrawOverlays(app)) return false
            if (owner != null) return true
            return try {
                val display = app.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
                    ?: return false
                val context = app.createWindowContext(display, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null)
                val windows = create(context, container) { owner = null }
                owner = windows
                windows.open()
                owner != null
            } catch (_: RuntimeException) {
                stop()
                false
            }
        }

        /** Closing an owner also releases this slot, even when the owner initiates shutdown. */
        fun stop() { owner?.close() }
    }
}

/** Shared permissions, screen and configuration lifecycle for an independently removable set of pets. */
internal abstract class OverlayOwner(
    context: Context,
    protected val container: AppContainer,
    private val onClosed: () -> Unit,
) : ContextWrapper(context), ComponentCallbacks {
    protected val windowManager: WindowManager = context.getSystemService(WindowManager::class.java)
    protected val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    protected val handler = Handler(Looper.getMainLooper())
    protected val density: Float get() = resources.displayMetrics.density
    protected val overlayAllowed: Boolean get() = container.screen.unlocked.value
    protected var stopping = false
    private var closed = false

    /** Register against the visual context, not against the activity that requested the pet. */
    fun open() {
        baseContext.registerComponentCallbacks(this)
        scope.launch { container.screen.unlocked.collect { if (!stopping) updateVisibility() } }
        scope.launch {
            while (isActive && !stopping) {
                delay(5_000L)
                if (!Settings.canDrawOverlays(this@OverlayOwner)) permissionLost()
            }
        }
        start()
    }

    /** Detach callbacks and windows together; a permission failure may also arrive during removal. */
    fun close() {
        if (closed) return
        closed = true
        stopping = true
        handler.removeCallbacksAndMessages(null)
        scope.cancel()
        try {
            baseContext.unregisterComponentCallbacks(this)
            releaseWindows()
        } finally {
            onClosed()
        }
    }

    /** Start the owner-specific session and data collectors. */
    protected abstract fun start()

    /** Hide on lock and restore the current layout on unlock. */
    protected abstract fun updateVisibility()

    /** Release artwork and all attached windows. */
    protected abstract fun releaseWindows()

    /** Stop on a revoked permission or invalid display token. */
    protected abstract fun permissionLost()

    /** Shared art is managed by the image cache, not by individual windows. */
    @Deprecated("No longer dispatched on recent Android releases")
    override fun onLowMemory() = Unit

    /** A detached view may be added again on the next visibility update. */
    protected fun addOverlayView(view: View, params: WindowManager.LayoutParams): Boolean = try {
        windowManager.addView(view, params)
        true
    } catch (_: SecurityException) {
        permissionLost()
        false
    } catch (_: WindowManager.BadTokenException) {
        permissionLost()
        false
    } catch (_: IllegalArgumentException) {
        false
    }

    /** The system can remove a window independently when the overlay grant goes away. */
    protected fun removeOverlayView(view: View) = withAttachedWindow { windowManager.removeView(view) }

    /** Submit only attached windows; a later layout pass can recover from a detached view. */
    protected fun updateOverlayLayout(view: View, params: WindowManager.LayoutParams) =
        withAttachedWindow { windowManager.updateViewLayout(view, params) }

    /** Tolerate an already detached view, but stop an owner that no longer has permission. */
    private inline fun withAttachedWindow(update: () -> Unit) {
        try {
            update()
        } catch (_: IllegalArgumentException) {
            // The view is no longer attached.
        } catch (_: SecurityException) {
            permissionLost()
        }
    }
}
