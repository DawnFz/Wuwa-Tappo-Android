package cn.ogay.wta.feature.bag

/** Center two columns of square plates and expose at most three complete rows at once. */
internal class PresetGridGeometry(private val gap: Int, private val maxSide: Int) {
    private var width = 0
    private var spacing = 0
    private var stride = 0
    private var start = 0
    private var rows = 0
    var side = 0
        private set
    val viewportHeight: Int get() = height(minOf(rows, VISIBLE_ROWS))
    val contentHeight: Int get() = height(rows)

    /** Reuse this result across layout passes, including panel resizes and changing slot counts. */
    fun measure(width: Int, count: Int) {
        this.width = width
        spacing = minOf(gap, width)
        side = minOf((width - spacing) / COLUMNS, maxSide)
        stride = side + spacing
        start = (width - side * COLUMNS - spacing) / 2
        rows = (count + COLUMNS - 1) / COLUMNS
    }

    /** Mirror physical placement without changing the slot order or stored IDs. */
    fun left(slot: Int, rtl: Boolean): Int {
        val x = start + slot % COLUMNS * stride
        return if (rtl) width - side - x else x
    }

    /** Keep the same vertical step for complete rows and a lone add slot. */
    fun top(slot: Int): Int = slot / COLUMNS * stride

    /** No trailing gap below the last visible row. */
    private fun height(rows: Int): Int = (rows * stride - spacing).coerceAtLeast(0)

    private companion object {
        const val COLUMNS = 2
        const val VISIBLE_ROWS = 3
    }
}
