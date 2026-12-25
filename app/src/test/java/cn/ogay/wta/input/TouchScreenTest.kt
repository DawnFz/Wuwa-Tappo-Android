package cn.ogay.wta.input

import android.view.InputDevice
import android.view.MotionEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Only a direct touchscreen and a fresh contact may produce a pulse. */
class TouchScreenTest {
    private val screen = """
        add device 3: /dev/input/event12
          name: "touch"
          events:
            KEY (0001): BTN_TOUCH*          KEY_WAKEUP
            ABS (0003): ABS_MT_POSITION_X    : value 0, min 0
                        ABS_MT_POSITION_Y    : value 0, min 0
                        ABS_MT_TRACKING_ID   : value 0, min 0
          input props:
            INPUT_PROP_DIRECT
    """.trimIndent()

    /** Do not combine capabilities across rows or select a touchpad, keyboard or pen. */
    @Test
    fun requiresOneCompleteDirectPanel() {
        val pad = screen.replace("DIRECT", "POINTER").replace("event12", "event3")
        val pen = screen.replace("BTN_TOUCH", "BTN_TOOL_PEN BTN_TOUCH").replace("event12", "event9")
        val keys = "add device 1: /dev/input/event1\n  events:\n    KEY (0001): KEY_ENTER"
        assertNull(touchscreen(sequenceOf(pad, keys, pen).flatMap { it.lineSequence() }))
        assertEquals("/dev/input/event12", touchscreen("$keys\n$pad\n$pen\n$screen".lineSequence()))
        for (bad in listOf("BTN_TOUCH", "ABS_MT_POSITION_Y", "INPUT_PROP_DIRECT")) {
            assertNull(touchscreen(screen.replace(bad, "OTHER").lineSequence()))
        }
        assertNull(touchscreen(screen.replace("event12", "event12;echo").lineSequence()))
    }

    /** An outside notification and the self window's down are distinct OS targets, not full gesture streams. */
    @Test
    fun windowModeAcceptsOnlyFirstFingerContactsFromTheTouchscreen() {
        for (action in listOf(MotionEvent.ACTION_OUTSIDE, MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP,
            MotionEvent.ACTION_MOVE, MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN)) {
            val first = action == MotionEvent.ACTION_OUTSIDE || action == MotionEvent.ACTION_DOWN
            for (source in listOf(InputDevice.SOURCE_TOUCHSCREEN, InputDevice.SOURCE_MOUSE, InputDevice.SOURCE_STYLUS)) {
                for (tool in listOf(MotionEvent.TOOL_TYPE_FINGER, MotionEvent.TOOL_TYPE_MOUSE, MotionEvent.TOOL_TYPE_STYLUS)) {
                    val valid = first && source == InputDevice.SOURCE_TOUCHSCREEN && tool == MotionEvent.TOOL_TYPE_FINGER
                    assertEquals(valid, isWindowFingerContact(action, source, tool, deviceId = 1))
                    assertEquals(false, isWindowFingerContact(action, source, tool, deviceId = -1))
                }
            }
        }
    }

    /** No touch position, movement, second finger, repeated press or release counts as another gesture. */
    @Test
    fun countOnlyTransitionsToContact() {
        val down = "0001 014a 00000001"
        val up = "0001 014a 00000000"
        val frames = listOf(
            up, "0001 001c 00000001", "0003 0039 00000001", down, down, "0003 0035 00000002",
            "0001 014a 00000002", "0003 0039 00000002", "0000 0000 00000000", up, down, up,
            "0001 014a 00000001more", "0001 014a 0000000", "", down,
        )
        val edges = TouchEdges()
        assertEquals(listOf(3, 10, frames.lastIndex), frames.indices.filter { edges.down(frames[it]) })
    }
}
