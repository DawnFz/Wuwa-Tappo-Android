package cn.ogay.wta.overlay

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class BurnInShiftTest {
    private val area = PetOverlayGeometry.PixelArea(left = 20, top = 40, right = 1060, bottom = 2200)
    private val size = PetOverlayGeometry.PixelSize(width = 300, height = 320)
    private val density = 3f

    @Test
    fun pathFormsClosedHamiltonianCycleOnSixBySixGrid() {
        val path = BurnInShift.PATH
        assertEquals(36, path.size)
        assertEquals(36, path.toSet().size)
        for ((x, y) in path) {
            assertTrue(x in 0..BurnInShift.MAX_GRID_INDEX)
            assertTrue(y in 0..BurnInShift.MAX_GRID_INDEX)
        }
        for (i in path.indices) {
            val a = path[i]
            val b = path[(i + 1) % path.size]
            val distance = abs(a.first - b.first) + abs(a.second - b.second)
            assertEquals("Step $i -> ${(i + 1) % path.size}", 1, distance)
        }
    }

    @Test
    fun stepZeroReturnsExactClampedAnchor() {
        val anchors = listOf(
            PetOverlayGeometry.PixelPoint(400, 900),
            PetOverlayGeometry.PixelPoint(area.left, area.top),
            PetOverlayGeometry.PixelPoint(area.right - size.width, area.bottom - size.height),
            PetOverlayGeometry.PixelPoint(area.right - size.width - 5, area.bottom - size.height - 3),
        )
        for (anchor in anchors) {
            assertEquals(anchor, BurnInShift.pointFor(anchor, area, size, density, stepCount = 0))
            assertEquals(anchor, BurnInShift.pointFor(anchor, area, size, density, stepCount = 0, reverse = true))
        }
    }

    @Test
    fun cornerAnchorsVisitAllDistinctPositionsInsideBounds() {
        val minX = area.left
        val maxX = area.right - size.width
        val minY = area.top
        val maxY = area.bottom - size.height
        val bottomRight = PetOverlayGeometry.PixelPoint(maxX, maxY)
        val topLeft = PetOverlayGeometry.PixelPoint(minX, minY)

        for (corner in listOf(bottomRight, topLeft)) {
            val visited = (0 until BurnInShift.PATH.size).map { step ->
                BurnInShift.pointFor(corner, area, size, density, step)
            }
            assertEquals(36, visited.toSet().size)
            for (point in visited) {
                assertTrue(point.x in minX..maxX)
                assertTrue(point.y in minY..maxY)
            }
            assertEquals(corner, BurnInShift.pointFor(corner, area, size, density, BurnInShift.PATH.size))
        }

        val firstMove = BurnInShift.pointFor(bottomRight, area, size, density, stepCount = 1)
        assertTrue(firstMove != bottomRight)
        assertTrue(firstMove.x <= maxX && firstMove.y <= maxY)
    }

    @Test
    fun reverseTraversesOppositeDirectionFromSameAnchor() {
        val anchor = PetOverlayGeometry.PixelPoint(400, 900)
        val forward = (0 until BurnInShift.PATH.size).map {
            BurnInShift.pointFor(anchor, area, size, density, it, reverse = false)
        }
        val reverse = (0 until BurnInShift.PATH.size).map {
            BurnInShift.pointFor(anchor, area, size, density, it, reverse = true)
        }
        assertEquals(forward.first(), reverse.first())
        for (i in 1 until BurnInShift.PATH.size) {
            assertEquals(forward[BurnInShift.PATH.size - i], reverse[i])
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun tickerFiresPeriodicallyOnlyWhileActive() = runTest {
        var ticks = 0
        val ticker = BurnInTicker(backgroundScope, intervalMs = 1_000L) { ticks++ }

        advanceTimeBy(3_000L)
        runCurrent()
        assertEquals(0, ticks)

        ticker.setActive(true)
        ticker.setActive(true)
        advanceTimeBy(2_500L)
        runCurrent()
        assertEquals(2, ticks)

        ticker.setActive(false)
        advanceTimeBy(5_000L)
        runCurrent()
        assertEquals(2, ticks)
    }
}
