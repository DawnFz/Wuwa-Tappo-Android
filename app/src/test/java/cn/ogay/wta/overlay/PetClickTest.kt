package cn.ogay.wta.overlay

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Local clicks and global finger contacts must not impersonate room events. */
class PetClickTest {
    /** A member remains draggable and can retry an image, but none of these clicks animate it. */
    @Test
    fun memberClicksNeverTriggerALocalHand() {
        for (finger in listOf(true, false)) {
            for (global in listOf(true, false)) {
                assertFalse(animateLocalPetClick(member = true, finger, global))
            }
        }
    }

    /** The self pet suppresses only the duplicate finger release, not a mouse or accessibility click. */
    @Test
    fun onlyAnAlreadyAnimatedFingerIsSuppressedForSelf() {
        assertFalse(animateLocalPetClick(member = false, finger = true, animatesFingerDown = true))
        assertTrue(animateLocalPetClick(member = false, finger = true, animatesFingerDown = false))
        assertTrue(animateLocalPetClick(member = false, finger = false, animatesFingerDown = true))
        assertTrue(animateLocalPetClick(member = false, finger = false, animatesFingerDown = false))
    }
}
