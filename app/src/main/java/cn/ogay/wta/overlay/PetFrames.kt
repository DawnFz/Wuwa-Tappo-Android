package cn.ogay.wta.overlay

/** A window owns at most one eye transition and one hand release, never a per-frame clock. */
internal abstract class PetFrames<T : Any> {
    private var enabled = false
    private var openHead: T? = null
    private var blinkHead: T? = null
    private var bodies: List<T?> = emptyList()
    private var left = false
    var pressed = false
        private set
    var head: T? = null
        private set
    var body: T? = null
        private set

    /** Post the reusable transition to the view's main-thread queue. */
    protected abstract fun schedule(action: Runnable, delayMs: Long)

    /** Retire a pending transition before changing its deadline or detaching. */
    protected abstract fun cancel(action: Runnable)

    /** Invalidate only when the visible bitmap changes. */
    protected abstract fun redraw()

    private val eyes = object : Runnable {
        override fun run() {
            val closed = blinkHead ?: return
            if (!enabled) return
            val closing = head === openHead
            head = if (closing) closed else openHead
            redraw()
            schedule(this, if (closing) BLINK_MS else BLINK_INTERVAL_MS)
        }
    }
    private val release = Runnable {
        pressed = false
        body = bodies.firstOrNull()
        redraw()
    }

    /** Retain the phase on a sprite swap, dropping deadlines for any newly unavailable layers. */
    fun bind(heads: List<T?>, bodies: List<T?>) {
        val wasClosed = head !== openHead
        val couldBlink = blinkHead != null
        val wasRaised = body !== this.bodies.firstOrNull()
        openHead = heads.firstOrNull()
        blinkHead = heads.getOrNull(1)?.takeIf { openHead != null && it !== openHead }
        head = if (wasClosed) blinkHead ?: openHead else openHead
        this.bodies = bodies
        body = if (wasRaised) raisedHand() else bodies.firstOrNull()
        if (pressed || wasRaised && body === bodies.firstOrNull()) cancel(release)
        pressed = false
        if (enabled && couldBlink != (blinkHead != null)) {
            if (couldBlink) cancel(eyes) else schedule(eyes, BLINK_INTERVAL_MS)
        }
    }

    /** Detaching or pausing restores the idle pose without leaving callbacks in the queue. */
    fun enable(value: Boolean) {
        if (enabled == value) return
        enabled = value
        if (value) {
            if (blinkHead != null) schedule(eyes, BLINK_INTERVAL_MS)
            return
        }
        if (blinkHead != null) cancel(eyes)
        val raised = pressed || body !== bodies.firstOrNull()
        if (raised) cancel(release)
        pressed = false
        if (head === openHead && !raised) return
        head = openHead
        body = bodies.firstOrNull()
        redraw()
    }

    /** Use one release timer for either an alternate hand or the optional static-art press. */
    fun tap(pressFallback: Boolean = false) {
        if (!enabled) return
        left = !left
        val normal = bodies.firstOrNull()
        val next = raisedHand()
        val press = pressFallback && next === normal
        if (pressed || body !== normal) cancel(release)
        if (press || next !== normal) schedule(release, TAP_MS)
        if (body === next && pressed == press) return
        pressed = press
        body = next
        redraw()
    }

    /** Optional hand frames use the same fallback as the artwork loader's normal pose. */
    private fun raisedHand(): T? = bodies.getOrNull(if (left) 1 else 2) ?: bodies.firstOrNull()

    private companion object {
        const val BLINK_INTERVAL_MS = 4_800L
        const val BLINK_MS = 150L
        const val TAP_MS = 160L
    }
}

/** Reference widths are constant across scales, so a name or count needs fitting only on change. */
internal class PetCaption(private val fit: (String, Float) -> String) {
    private var source: String? = null
    private var member = false
    var shown = ""
        private set

    /** Return whether the label geometry or visible (possibly truncated) text changed. */
    fun update(member: Boolean, name: String, count: String): Boolean {
        val text = if (member) name else count
        val switched = this.member != member
        if (!switched && source == text) return false
        this.member = member
        source = text
        val result = fit(text, if (member) 156f else 100f)
        val dirty = switched || shown != result
        shown = result
        return dirty
    }
}
