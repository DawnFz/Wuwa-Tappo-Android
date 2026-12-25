package cn.ogay.wta.input

import android.view.InputDevice
import android.view.MotionEvent
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged

/** The system targets one window with DOWN or OUTSIDE. Never inspect position, text or another app's identity. */
internal fun isWindowFingerContact(action: Int, source: Int, tool: Int, deviceId: Int): Boolean =
    (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_OUTSIDE) && deviceId > 0 &&
        source and InputDevice.SOURCE_TOUCHSCREEN == InputDevice.SOURCE_TOUCHSCREEN &&
        tool == MotionEvent.TOOL_TYPE_FINGER

/** Best-effort events from the existing self window, never from an invisible or full-screen listener. */
internal class WindowTouches {
    private val watching = MutableStateFlow(false)
    private val contacts = MutableSharedFlow<Unit>(extraBufferCapacity = 64)

    /** A detached, hidden or pass-through pet cannot provide this mode. */
    fun setWatching(value: Boolean) {
        watching.value = value
    }

    /** Only live subscribers can receive this contact; a new task cannot replay an old one. */
    fun down() {
        if (watching.value) contacts.tryEmit(Unit)
    }

    /** Stop the gesture collector before announcing a pause, and recheck the keyguard before forwarding. */
    fun signals(unlocked: StateFlow<Boolean>, allowed: () -> Boolean): Flow<TouchSignal> = channelFlow {
        combine(watching, unlocked) { visible, awake -> visible && awake && allowed() }
            .distinctUntilChanged().collectLatest { active ->
                if (!active) {
                    send(TouchSignal.Paused)
                    return@collectLatest
                }
                send(TouchSignal.Ready)
                contacts.collect {
                    if (watching.value && unlocked.value && allowed()) send(TouchSignal.Down)
                }
            }
    }
}
