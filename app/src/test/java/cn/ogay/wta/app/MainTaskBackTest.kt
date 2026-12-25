package cn.ogay.wta.app

import androidx.activity.OnBackPressedDispatcher
import androidx.activity.OnBackPressedDispatcherOwner
import androidx.activity.addCallback
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Drive AndroidX's real dispatcher without requiring an Android task manager. */
class MainTaskBackTest : OnBackPressedDispatcherOwner {
    override val lifecycle = LifecycleRegistry.createUnsafe(this)
    private var pops = 0
    override val onBackPressedDispatcher = OnBackPressedDispatcher { pops++ }

    /** Each return must keep the same task, even while the launcher is still finishing. */
    @Test
    fun backBackgroundsTheTaskAcrossRepeatedResumes() {
        var moves = 0
        backgroundMainOnBack { nonRoot ->
            assertTrue(nonRoot)
            moves++
            true
        }
        repeat(3) {
            lifecycle.currentState = Lifecycle.State.RESUMED
            onBackPressedDispatcher.onBackPressed()
            lifecycle.currentState = Lifecycle.State.CREATED
            assertFalse(onBackPressedDispatcher.hasEnabledCallbacks())
        }
        lifecycle.currentState = Lifecycle.State.DESTROYED
        assertEquals(3, moves)
        assertEquals(0, pops)
    }

    /** A nested screen handles Back first. A rejected move delegates once, without recursion. */
    @Test
    fun nestedBackAndRejectedMoveStillHaveANormalExit() {
        var moves = 0
        backgroundMainOnBack { ++moves > 1 }
        val nested = onBackPressedDispatcher.addCallback(this) { isEnabled = false }
        lifecycle.currentState = Lifecycle.State.RESUMED
        onBackPressedDispatcher.onBackPressed()
        assertFalse(nested.isEnabled)
        assertEquals(0, moves)
        onBackPressedDispatcher.onBackPressed()
        assertEquals(1, pops)
        onBackPressedDispatcher.onBackPressed()
        assertEquals(2, moves)
        assertEquals(1, pops)
    }
}
