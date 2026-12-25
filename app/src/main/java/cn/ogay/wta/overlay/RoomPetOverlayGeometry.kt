package cn.ogay.wta.overlay

import cn.ogay.wta.core.data.MemberPosition
import cn.ogay.wta.core.model.PetOverlayConfig
import cn.ogay.wta.overlay.PetOverlayGeometry.PixelArea
import cn.ogay.wta.overlay.PetOverlayGeometry.PixelPoint
import cn.ogay.wta.overlay.PetOverlayGeometry.PixelSize

/** Only automatic member windows yield to the self window and explicit user placements. */
object RoomPetOverlayGeometry {
    const val GRID_GAP_DP = 4f

    /** Size members from the slider even when the self window is absent. */
    fun memberSize(config: PetOverlayConfig, density: Float): PixelSize = PetOverlayGeometry.petSize(config, density)

    /** Reserve all visible anchors first, even if their rows come last in the roster. */
    fun positions(
        uids: Set<Int>,
        area: PixelArea,
        size: PixelSize,
        density: Float,
        self: PixelArea?,
        saved: Map<Int, MemberPosition>,
        dragging: Map<Int, PixelPoint>,
    ): Map<Int, PixelPoint> {
        val result = mutableMapOf<Int, PixelPoint>()
        val blocked = mutableListOf<PixelArea>()
        if (self != null) blocked += self
        for (uid in uids) {
            val point = dragging[uid]?.let {
                PixelPoint(
                    PetOverlayGeometry.clampX(it.x, area, size.width),
                    PetOverlayGeometry.clampY(it.y, area, size.height),
                )
            } ?: saved[uid]?.let {
                PixelPoint(
                    PetOverlayGeometry.xForFraction(area, size.width, it.xFraction),
                    PetOverlayGeometry.yForFraction(area, size.height, it.yFraction),
                )
            } ?: continue
            result[uid] = point
            blocked += point.bounds(size.width, size.height)
        }
        val auto = uids - result.keys
        val free = layout(auto.size, area, size.width, size.height, density, blocked)
        auto.forEachIndexed { i, uid -> result[uid] = free[i] }
        return result
    }

    /** Pack from the bottom right, relaxing the gap before allowing any overlap. */
    internal fun layout(
        count: Int,
        area: PixelArea,
        windowWidth: Int,
        windowHeight: Int,
        density: Float,
        obstacles: List<PixelArea> = emptyList(),
    ): List<PixelPoint> {
        if (count <= 0 || windowWidth <= 0 || windowHeight <= 0) return emptyList()
        val gap = PetOverlayGeometry.dp(GRID_GAP_DP, density).coerceAtLeast(0)
        val occupied = obstacles.toMutableList()
        val limits = PixelArea(
            area.left, area.top, maxOf(area.left, area.right - windowWidth), maxOf(area.top, area.bottom - windowHeight),
        )
        return List(count) {
            val point = findSpot(limits, windowWidth, windowHeight, occupied, gap)
                ?: findSpot(limits, windowWidth, windowHeight, occupied, 0)
                ?: spreadOverflow(limits, windowWidth, windowHeight, occupied)
            occupied += point.bounds(windowWidth, windowHeight)
            point
        }
    }

    /** A free rectangle can slide down to an edge, then left past every blocker on that row. */
    private fun findSpot(limits: PixelArea, w: Int, h: Int, taken: List<PixelArea>, gap: Int): PixelPoint? {
        val rows = taken.mapTo(mutableSetOf(limits.bottom)) { it.top - h - gap }
        for (y in rows.sortedDescending()) {
            if (y !in limits.top..limits.bottom) continue
            var x = limits.right
            while (x >= limits.left) {
                val blocker = taken.firstOrNull {
                    it.left < x + w + gap && it.right + gap > x && it.top < y + h + gap && it.bottom + gap > y
                } ?: return PixelPoint(x, y)
                x = blocker.left - w - gap
            }
        }
        return null
    }

    /** In a full viewport, favour distinct origins with minimal covered area over coincident rows. */
    private fun spreadOverflow(limits: PixelArea, w: Int, h: Int, taken: List<PixelArea>): PixelPoint {
        val xs = samples(limits.left, limits.right, w)
        val ys = samples(limits.top, limits.bottom, h)
        var best = PixelPoint(limits.right, limits.bottom)
        var score = Long.MAX_VALUE
        for (y in ys) for (x in xs) {
            var overlap = 0L
            for (other in taken) {
                if (other.left == x && other.top == y) {
                    overlap = Long.MAX_VALUE
                    break
                }
                val dx = (minOf(x + w, other.right) - maxOf(x, other.left)).coerceAtLeast(0)
                val dy = (minOf(y + h, other.bottom) - maxOf(y, other.top)).coerceAtLeast(0)
                overlap += dx.toLong() * dy
            }
            if (overlap < score) {
                best = PixelPoint(x, y)
                score = overlap
            }
        }
        return best
    }

    /** Include both ends even when the usable travel is narrower than half a window. */
    private fun samples(start: Int, end: Int, size: Int): List<Int> {
        val step = maxOf(1, minOf(size / 2, (end - start) / 6))
        val points = (end downTo start step step).toList()
        return if (points.last() == start) points else points + start
    }

    /** Convert an upper-left window origin to exclusive right/bottom edges. */
    private fun PixelPoint.bounds(width: Int, height: Int) = PixelArea(x, y, x + width, y + height)
}
