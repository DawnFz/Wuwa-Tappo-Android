package cn.ogay.wta.overlay

import cn.ogay.wta.core.model.ChestPlace
import cn.ogay.wta.core.model.PetOverlayConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PetOverlayGeometryTest {
    private val density = 2f

    /** Sequential bursts must reuse the same immutable eight offsets, including negative wrap. */
    @Test
    fun bubbleBurstsReuseOnlyEightOffsets() {
        val offsets = java.util.IdentityHashMap<Pair<Float, Float>, Unit>()
        for (i in -32 until 32) offsets[PetOverlayGeometry.emoteOffset(i)] = Unit
        assertEquals(-6f to -42f, PetOverlayGeometry.emoteOffset(-1))
        assertEquals(-30f to -40f, PetOverlayGeometry.emoteOffset(8))
        assertEquals(8, offsets.size)
    }

    @Test
    fun selfWindowStopsAtTheToolbarWithoutChangingTheArtworkScale() {
        val size = PetOverlayGeometry.petSize(PetOverlayConfig(sizePercent = 100), density)

        assertEquals(240, size.width)
        assertEquals(256, size.height)

        val larger = PetOverlayGeometry.petSize(PetOverlayConfig(sizePercent = 150), density)
        assertEquals(360, larger.width)
        assertEquals(383, larger.height)

        assertEquals(size, PetOverlayGeometry.selfSize(PetOverlayConfig(sizePercent = 100), density, showChestBar = false))
        val withChest = PetOverlayGeometry.selfSize(PetOverlayConfig(sizePercent = 100), density, showChestBar = true)
        assertEquals(240, withChest.width)
        assertEquals(294, withChest.height)

        val area = PetOverlayGeometry.PixelArea(16, 116, 1064, 2138)
        val anchor = PetOverlayGeometry.PixelPoint(
            PetOverlayGeometry.xForFraction(area, withChest.width, 1f),
            PetOverlayGeometry.yForFraction(area, withChest.height, 1f),
        )
        val passThrough = PetOverlayGeometry.selfWindow(anchor, withChest, area, clickThrough = true)
        assertEquals(withChest.width, passThrough.size.width)
        assertEquals(anchor.y + withChest.height, passThrough.y + passThrough.size.height)
        assertTrue(passThrough.y >= area.top)
    }

    @Test
    fun memberSizeUsesTheSameBaseSize() {
        val size = PetOverlayGeometry.memberSize(100, density)
        assertEquals(240, size.width)
        assertEquals(256, size.height)
    }

    @Test
    fun usableAreaUsesOneThirdOfTheOldRightGapOnEveryEdge() {
        val area = PetOverlayGeometry.usableArea(
            screenLeft = 0,
            screenTop = 0,
            screenRight = 1080,
            screenBottom = 2400,
            insetLeft = 0,
            insetTop = 100,
            insetRight = 0,
            insetBottom = 150,
            density = density,
        )

        // At 100%: (8dp + 120dp × 48/200) × 2 px/dp ÷ 3, rounded once.
        assertEquals(25, area.left)
        assertEquals(125, area.top)
        assertEquals(1055, area.right)
        assertEquals(2225, area.bottom)
    }

    /** A full-screen landscape app may still report the hidden status bar in stable insets. */
    @Test
    fun immersiveLandscapeIgnoresTheStaleStatusBarWhenDraggingToTheTop() {
        val area = PetOverlayGeometry.usableArea(0, 0, 2400, 1080, 96, 120, 0, 42, density)
        val drag = PetDrag(200, 300, 100f, 100f, area.landscape)
        assertTrue(drag.move(100f, -5_000f, area, 240, 256))
        assertEquals(25, drag.y)
        assertEquals(121, area.left)
        assertEquals(1013, area.bottom)
        assertEquals(drag.y, PetOverlayGeometry.yForFraction(area, 256, 0f))
    }

    /** A real cutout stays protected even when a vendor reports an oversized landscape status bar. */
    @Test
    fun landscapeKeepsHardwareSafetyAndUsesRawDimensionsBeforeInsets() {
        val wide = PetOverlayGeometry.usableArea(0, 0, 1200, 1100, 190, 500, 0, 42, density, cutoutTop = 33)
        assertTrue(wide.landscape)
        assertEquals(58, wide.top)
        assertEquals(215, wide.left)
        val tall = PetOverlayGeometry.usableArea(0, 0, 1100, 1200, 0, 120, 0, 42, density, cutoutTop = 33)
        assertFalse(tall.landscape)
        assertEquals(145, tall.top)
    }

    /** Rotation during a drag must not turn an old screen pixel into an anchor for the new orientation. */
    @Test
    fun switchingOrientationRetiresAnOldGestureAndChoosesTheOtherAnchor() {
        val tall = PetOverlayGeometry.PixelArea(0, 0, 1080, 2400)
        val wide = PetOverlayGeometry.PixelArea(0, 0, 2400, 1080)
        val config = PetOverlayConfig(xFraction = .25f, yFraction = .5f, landscapeXFraction = 1f, landscapeYFraction = 0f)
        val size = PetOverlayGeometry.petSize(config, density)
        assertEquals(PetOverlayGeometry.PixelPoint(210, 1072), PetOverlayGeometry.position(config, tall, size))
        assertEquals(PetOverlayGeometry.PixelPoint(2160, 0), PetOverlayGeometry.position(config, wide, size))
        val drag = PetDrag(200, 300, 80f, 80f, tall.landscape)
        assertTrue(drag.move(90f, 80f, tall, size.width, size.height))
        assertFalse(drag.move(120f, 120f, wide, size.width, size.height))
        assertFalse(drag.belongsTo(wide))
        assertEquals(210, drag.x)
        assertEquals(300, drag.y)
    }

    /** A scaled pet at either drag limit keeps the same margin from the notch, bars and side insets. */
    @Test
    fun draggingAndRestoringUseTheSameScaledMarginInsideAsymmetricInsets() {
        for ((percent, margin) in listOf(60 to 25, 80 to 31, 100 to 37, 150 to 51)) {
            val config = PetOverlayConfig(sizePercent = percent).sanitized()
            val area = PetOverlayGeometry.usableArea(10, 20, 1210, 2420, 60, 120, 15, 40, 3f, config.sizePercent)
            val size = PetOverlayGeometry.petSize(config, 3f)
            assertEquals(RoomPetOverlayGeometry.memberSize(config, 3f), size)
            val drag = PetDrag(300, 500, 30f, 40f)
            assertTrue(drag.move(-5000f, -5000f, area, size.width, size.height))
            assertEquals(70 + margin, drag.x)
            assertEquals(140 + margin, drag.y)
            assertTrue(drag.move(5000f, 5000f, area, size.width, size.height))
            assertEquals(1195 - margin, drag.x + size.width)
            assertEquals(2380 - margin, drag.y + size.height)
            assertEquals(drag.x, PetOverlayGeometry.xForFraction(area, size.width, 1f))
            assertEquals(drag.y, PetOverlayGeometry.yForFraction(area, size.height, 1f))
        }
    }

    /** Every slider stop keeps equal physical insets, including a notch changing sides after rotation. */
    @Test
    fun scaledMarginsRoundOnlyOnceOnEitherSideOfACutout() {
        for (percent in 60..150) for (density in listOf(1f, 2.625f, 3.5f)) {
            val gap = ((8.0 + percent * 0.288) * density / 3.0 + 0.5).toInt()
            for (left in listOf(0, 96)) {
                val right = 96 - left
                val area = PetOverlayGeometry.usableArea(0, 0, 2400, 1080, left, 0, right, 42, density, percent)
                val expected = PetOverlayGeometry.PixelArea(left + gap, gap, 2400 - right - gap, 1038 - gap)
                assertEquals("$percent% at $density; left inset $left", expected, area)
            }
        }
    }

    @Test
    fun fractionMapsIntoFreeAreaAndRoundTrips() {
        val area = PetOverlayGeometry.PixelArea(16, 116, 1064, 2138)
        val width = 298
        val height = 256

        val x = PetOverlayGeometry.xForFraction(area, width, 1f)
        val y = PetOverlayGeometry.yForFraction(area, height, 1f)

        assertEquals(766, x)
        assertEquals(1882, y)
        assertEquals(1f, PetOverlayGeometry.xFractionFor(x, area, width), 0.0001f)
        assertEquals(1f, PetOverlayGeometry.yFractionFor(y, area, height), 0.0001f)
    }

    @Test
    fun clampKeepsWindowInsideAvailableArea() {
        val area = PetOverlayGeometry.PixelArea(16, 116, 1064, 2138)

        assertEquals(16, PetOverlayGeometry.clampX(-500, area, 298))
        assertEquals(766, PetOverlayGeometry.clampX(5000, area, 298))
        assertEquals(116, PetOverlayGeometry.clampY(-500, area, 256))
        assertEquals(1882, PetOverlayGeometry.clampY(5000, area, 256))
    }

    /** Keep the pet's visible bounds fixed; every staggered flight must fit without moving the window. */
    @Test
    fun passThroughContainsEveryEmoteWithoutMovingThePetOrItsFooter() {
        for (percent in 60..150) for (density in listOf(1f, 2.625f, 3.5f)) {
            val config = PetOverlayConfig(sizePercent = percent, clickThrough = true)
            val pet = PetOverlayGeometry.petSize(config, density)
            for (area in listOf(PetOverlayGeometry.PixelArea(22, 95, 1100, 2350),
                PetOverlayGeometry.PixelArea(120, 33, 2350, 1030))) {
                for (fraction in listOf(0f, 0.01f, 0.5f, 1f)) {
                    val anchor = PetOverlayGeometry.PixelPoint(
                        PetOverlayGeometry.xForFraction(area, pet.width, fraction),
                        PetOverlayGeometry.yForFraction(area, pet.height, fraction),
                    )
                    val frame = PetOverlayGeometry.selfWindow(anchor, pet, area, clickThrough = true)
                    assertEquals(anchor.x, frame.x)
                    assertEquals(anchor.y, frame.y + frame.headroom)
                    assertEquals(anchor.y + pet.height, frame.y + frame.size.height)
                    assertEquals(pet.width, frame.size.width)
                    assertTrue(frame.y >= area.top)
                    repeat(8) { index ->
                        val (x, y) = PetOverlayGeometry.emoteOffset(index)
                        val bubble = PetOverlayGeometry.emoteBubbleWindow(anchor.x, anchor.y, pet.width, false, x, y, area)
                        assertTrue(bubble.x >= frame.x && bubble.x + bubble.width <= frame.x + frame.size.width)
                        assertTrue(bubble.y >= frame.y && bubble.y + bubble.height <= frame.y + frame.size.height)
                    }
                    val live = PetOverlayGeometry.selfWindow(anchor, pet, area, clickThrough = false)
                    assertEquals(0, live.headroom)
                    assertEquals(anchor.y, live.y)
                    assertEquals(pet, live.size)
                }
            }
        }
    }

    @Test
    fun emoteBubbleHelpersUseTheOriginal80ReferenceUnits() {
        assertEquals(97, PetOverlayGeometry.emoteBubbleImageSize(241, member = false))
        assertEquals(96, PetOverlayGeometry.emoteBubbleImageSize(240, member = false))
        assertEquals(96, PetOverlayGeometry.emoteBubbleImageSize(240, member = true))
    }

    @Test
    fun emoteBubbleWindowHoldsTheWholeRiseAndStaysInsideTheArea() {
        val area = PetOverlayGeometry.PixelArea(16, 116, 1064, 2138)
        val bubble = PetOverlayGeometry.emoteBubbleWindow(
            petX = 700,
            petY = 1500,
            petWidth = 240,
            member = false,
            offsetX = -30f,
            offsetY = -40f,
            area = area,
        )

        assertEquals(96f, bubble.imageSize, 0.01f)
        assertEquals(122.4f, bubble.rise, 0.01f)
        assertEquals(104, bubble.width)
        assertEquals(227, bubble.height)
        assertEquals(732, bubble.x)
        assertEquals(1417, bubble.y)
        assertTrue(bubble.x >= area.left && bubble.y >= area.top)
        assertTrue(bubble.x + bubble.width <= area.right)
        assertTrue(bubble.y + bubble.height <= area.bottom)
    }

    @Test
    fun emoteBubbleRiseShrinksNearTheTopEdge() {
        val area = PetOverlayGeometry.PixelArea(0, 0, 1000, 1000)
        val bubble = PetOverlayGeometry.emoteBubbleWindow(
            petX = 500,
            petY = 0,
            petWidth = 200,
            member = false,
            offsetX = 0f,
            offsetY = 0f,
            area = area,
        )

        assertEquals(80f, bubble.imageSize, 0.01f)
        assertEquals(72.8f, bubble.rise, 0.01f)
        assertEquals(0, bubble.y)
        assertEquals(160, bubble.height)
    }

    @Test
    fun menuWindowScalesWithPetWidthUnchangedAspect() {
        val menu = PetOverlayGeometry.emoteMenuSize(240)
        assertEquals(144, menu.width)
        assertEquals(256, menu.height)
    }

    @Test
    fun menuPositionSitsLeftOfPetAndClampsToSafeArea() {
        val area = PetOverlayGeometry.PixelArea(16, 116, 1064, 2138)
        val menu = PetOverlayGeometry.emoteMenuSize(240)
        val position = PetOverlayGeometry.emoteMenuPosition(
            petX = 700,
            petY = 1500,
            petWidth = 240,
            menuWidth = menu.width,
            menuHeight = menu.height,
            area = area,
        )
        assertEquals(666, position.x)
        assertEquals(1500, position.y)

        val clamped = PetOverlayGeometry.emoteMenuPosition(
            petX = 20,
            petY = 100,
            petWidth = 240,
            menuWidth = menu.width,
            menuHeight = menu.height,
            area = area,
        )
        assertEquals(area.left, clamped.x)
        assertEquals(area.top, clamped.y)
    }

    @Test
    fun chestRewardImageSizeScalesWithPetWidth() {
        assertEquals(94, PetOverlayGeometry.chestRewardImageSize(200))
        assertEquals(113, PetOverlayGeometry.chestRewardImageSize(240))
        assertEquals(170, PetOverlayGeometry.chestRewardImageSize(360))
    }

    @Test
    fun chestRewardBubbleBiasesToSlotAndShrinksNearTopEdge() {
        val area = PetOverlayGeometry.PixelArea(16, 116, 1064, 2138)
        val left = PetOverlayGeometry.chestRewardBubbleWindow(
            petX = 700, petY = 1200, petWidth = 240, place = ChestPlace.LEFT, area = area,
        )
        val right = PetOverlayGeometry.chestRewardBubbleWindow(
            petX = 700, petY = 1200, petWidth = 240, place = ChestPlace.RIGHT, area = area,
        )
        assertTrue(left.x < right.x)
        assertEquals(left.y, right.y)
        assertEquals(left.width, right.width)
        assertEquals(left.height, right.height)
        assertEquals(112.8f, left.imageSize, 0.01f)
        assertEquals(115.2f, left.rise, 0.01f)

        val nearTop = PetOverlayGeometry.chestRewardBubbleWindow(
            petX = 500, petY = 116, petWidth = 200, place = ChestPlace.RIGHT, area = area,
        )
        assertEquals(area.top, nearTop.y)
        assertTrue(nearTop.rise < PetOverlayGeometry.CHEST_REWARD_MAX_RISE)
        assertTrue(nearTop.x >= area.left && nearTop.x + nearTop.width <= area.right)
    }

    @Test
    fun passThroughContainsBothChestRewardBubbles() {
        for (percent in 60..150) for (density in listOf(1f, 2.625f, 3.5f)) {
            val config = PetOverlayConfig(sizePercent = percent, clickThrough = true)
            val pet = PetOverlayGeometry.selfSize(config, density, showChestBar = true)
            for (area in listOf(
                PetOverlayGeometry.PixelArea(22, 95, 1100, 2350),
                PetOverlayGeometry.PixelArea(120, 33, 2350, 1030),
            )) {
                for (fraction in listOf(0f, 0.5f, 1f)) {
                    val anchor = PetOverlayGeometry.PixelPoint(
                        PetOverlayGeometry.xForFraction(area, pet.width, fraction),
                        PetOverlayGeometry.yForFraction(area, pet.height, fraction),
                    )
                    val frame = PetOverlayGeometry.selfWindow(anchor, pet, area, clickThrough = true)
                    for (place in ChestPlace.entries) {
                        val bubble = PetOverlayGeometry.chestRewardBubbleWindow(
                            anchor.x, anchor.y, pet.width, place, area,
                        )
                        assertTrue(bubble.x >= frame.x && bubble.x + bubble.width <= frame.x + frame.size.width)
                        assertTrue(bubble.y >= frame.y && bubble.y + bubble.height <= frame.y + frame.size.height)
                    }
                }
            }
        }
    }
}
