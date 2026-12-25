package cn.ogay.wta.overlay

import cn.ogay.wta.core.model.AppearanceSelection
import cn.ogay.wta.core.model.OutfitMode
import cn.ogay.wta.core.model.PetInput
import cn.ogay.wta.core.model.PetOverlayConfig
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** Local window state must never alter a persistent choice or trigger immediate scheduled actions. */
@OptIn(ExperimentalCoroutinesApi::class)
class PetSessionTest {
    /** Legacy enabled installations retain auto-start, never random actions. */
    @Test
    fun bootChoiceDoesNotEnableDisabledPetOrBlockAnUpdate() {
        val enabled = PetOverlayConfig(enabled = true)
        assertTrue(enabled.shouldRestore(afterBoot = true))
        assertFalse(enabled.copy(restoreOnBoot = false).shouldRestore(afterBoot = true))
        assertTrue(enabled.copy(restoreOnBoot = false).shouldRestore(afterBoot = false))
        assertFalse(PetOverlayConfig().shouldRestore(afterBoot = false))
        assertFalse(PetOverlayConfig().shouldRestore(afterBoot = true))
        assertFalse(enabled.rotateLocally)
        assertEquals(0, enabled.tapEmotePercent)
    }

    /** Manual fallback requires a touchable pet and respects the probability endpoints. */
    @Test
    fun tapEmotesAreOptInAndRespectPassThrough() {
        val config = PetOverlayConfig(enabled = true)
        val certain = config.copy(tapEmotePercent = 101).sanitized()
        assertEquals(100, certain.tapEmotePercent)
        assertEquals(0, config.copy(tapEmotePercent = -1).sanitized().tapEmotePercent)
        assertNull(config.tapEmote(listOf(11)))
        assertNull(certain.tapEmote(emptyList()))
        assertNull(certain.copy(clickThrough = true).tapEmote(listOf(11)))
        assertNull(certain.copy(enabled = false).tapEmote(listOf(11)))
        assertEquals(11, certain.tapEmote(listOf(0, 11, -1)))
        val random = Random(0)
        val choices = List(100) { certain.copy(tapEmotePercent = 50).tapEmote(listOf(11, 12), random) }
        assertEquals(setOf(null, 11, 12), choices.toSet())
    }

    /** Exactly one source rolls per contact; pass-through suppresses only manual interaction. */
    @Test
    fun liveScreenContactsReplaceRatherThanDuplicatePetTapEmotes() {
        val config = PetOverlayConfig(enabled = true, tapEmotePercent = 100)
        for (active in listOf(false, true)) {
            for (through in listOf(false, true)) {
                val pet = config.copy(clickThrough = through)
                val triggers = PetInput.entries.filter { source ->
                    pet.tapEmote(listOf(9), source = source, counting = active) == 9
                }
                val expected = when {
                    active -> listOf(PetInput.SCREEN)
                    through -> emptyList()
                    else -> listOf(PetInput.PET)
                }
                assertEquals(expected, triggers)
            }
        }
        for (disabled in listOf(config.copy(enabled = false), config.copy(tapEmotePercent = 0))) {
            assertNull(disabled.tapEmote(listOf(9), source = PetInput.SCREEN, counting = true))
        }
        assertNull(config.tapEmote(listOf(0, -1), source = PetInput.SCREEN, counting = true))
    }

    /** Bursts still animate locally without broadcasting each high-frequency input to the room. */
    @Test
    fun automaticRoomEmotesDoNotQueueBurstsOrDelayExplicitPicks() {
        val gate = RoomEmoteGate()
        assertTrue(gate.allow(0, automatic = true))
        assertFalse(gate.allow(1, automatic = true))
        assertTrue(gate.allow(500, automatic = false))
        assertFalse(gate.allow(999, automatic = true))
        assertTrue(gate.allow(1_000, automatic = true))
    }

    /** A stale hide or show notification action is idempotent across both services. */
    @Test
    fun sharedTemporaryVisibilityHasNoSavedState() {
        val session = PetWindowSession()
        val bounds = PetOverlayGeometry.PixelArea(4, 8, 126, 170)
        session.setSelfBounds(bounds)
        assertEquals(bounds, session.selfBounds.value)
        repeat(2) { session.setHidden(true) }
        assertTrue(session.hidden.value)
        assertNull(session.selfBounds.value)
        session.setSelfBounds(bounds)
        assertNull(session.selfBounds.value)
        repeat(2) { session.setHidden(false) }
        assertFalse(session.hidden.value)
        assertNull(session.selfBounds.value)
        assertFalse(PetWindowSession().hidden.value)
    }

    /** An invisible or disabled window must not leave a timer running. */
    @Test
    fun rotationRequiresEnabledVisibleAndPositiveAccount() {
        val config = PetOverlayConfig(enabled = true, rotateLocally = true)
        val source = AppearanceSelection(1, 0, emptyList())
        val key = RotationKey(7, source, OutfitMode.FULL)
        assertEquals(key, RotationKey.active(config, true, 7, source))
        assertNull(RotationKey.active(config, false, 7, source))
        assertNull(RotationKey.active(config.copy(enabled = false), true, 7, source))
        assertNull(RotationKey.active(config.copy(rotateLocally = false), true, 7, source))
        assertNull(RotationKey.active(config, true, 0, source))
    }

    /** Changing account or mode starts a new interval; repeated window updates do not. */
    @Test
    fun timerWaitsAFullIntervalAndCancelsOnDetach() = runTest {
        val ticks = mutableListOf<RotationKey>()
        val key = RotationKey(1, AppearanceSelection(3, 4, listOf(8)), OutfitMode.CHARACTER)
        val timer = PetRotation(backgroundScope) { ticks.add(it) }
        timer.update(key)
        advanceTimeBy(1_799_999)
        timer.update(key)
        assertTrue(ticks.isEmpty())
        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf(key), ticks)
        advanceTimeBy(1_200_000)
        val other = key.copy(accountId = 2, mode = OutfitMode.ACCESSORY)
        timer.update(other)
        advanceTimeBy(600_001)
        assertEquals(listOf(key), ticks)
        advanceTimeBy(1_200_000)
        assertEquals(listOf(key, other), ticks)
        timer.update(null)
        advanceTimeBy(3_600_000)
        assertEquals(2, ticks.size)
    }
}
