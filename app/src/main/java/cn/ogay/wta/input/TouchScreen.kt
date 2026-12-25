package cn.ogay.wta.input

/** Only an explicit choice can be remembered. Never switch to the other provider on failure. */
internal enum class TouchMode(val label: String) { SHIZUKU("Shizuku"), ROOT("ROOT"), WINDOW("悬浮窗") }

/** The app receives only a pulse or a lifecycle signal, never an input event. */
internal enum class TouchSignal { Ready, Paused, Down }

private val deviceHeader = Regex("""add device [0-9]+: (/dev/input/event[0-9]+)""")

/** Select one direct multi-touch panel by capabilities. Never fall back to streaming all devices. */
internal fun touchscreen(listing: Sequence<String>): String? {
    var path: String? = null
    var direct = false
    var contact = false
    var horizontal = false
    var vertical = false
    var excluded = false
    for (line in listing + "add device end") {
        if (line.startsWith("add device ")) {
            if (path != null && direct && contact && horizontal && vertical && !excluded) return path
            path = deviceHeader.matchEntire(line.trimEnd())?.groupValues?.get(1)
            direct = false
            contact = false
            horizontal = false
            vertical = false
            excluded = false
        } else if (path != null && !line.trimStart().startsWith("name:")) {
            direct = direct || line.trim() == "INPUT_PROP_DIRECT"
            contact = contact || "BTN_TOUCH" in line
            horizontal = horizontal || "ABS_MT_POSITION_X" in line
            vertical = vertical || "ABS_MT_POSITION_Y" in line
            excluded = excluded || "INPUT_PROP_POINTER" in line || "BTN_TOOL_PEN" in line || "KEY_ENTER" in line
        }
    }
    return null
}

/** BTN_TOUCH covers the first finger down through the last finger up. Ignore all other event records. */
internal class TouchEdges {
    private var pressed = false

    /** Accept only the exact unlabelled down edge; no coordinate or key values are parsed. */
    fun down(record: String): Boolean {
        when (record) {
            "0001 014a 00000000" -> pressed = false
            "0001 014a 00000001" -> if (!pressed) {
                pressed = true
                return true
            }
        }
        return false
    }
}
