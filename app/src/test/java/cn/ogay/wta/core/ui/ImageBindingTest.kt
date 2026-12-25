package cn.ogay.wta.core.ui

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

/** Exercise the real binding transitions on a deterministic scheduler, without Android drawables. */
@OptIn(ExperimentalCoroutinesApi::class)
class ImageBindingTest {
    private val surface = Surface()
    private val loads = mutableListOf<CompletableDeferred<Any?>>()

    /** No request may start twice, before dispatch, during a wait or after a successful display. */
    @Test
    fun rapidRebindingCoalescesQueuedPendingAndDisplayedRequests() = runTest {
        repeat(50) { bind(this) }
        runCurrent()
        repeat(50) { bind(this) }
        runCurrent()
        val image = Any()
        loads.single().complete(image)
        runCurrent()
        repeat(50) { bind(this) }
        runCurrent()
        assertEquals(1, loads.size)
        assertEquals(listOf(image), surface.updates)
        assertSame(image, surface.current)
    }

    /** Returning to A must not grant the first A permission to draw, even with the same dimensions. */
    @Test
    fun lateAAndBDoNotReplaceNewA() = runTest {
        for (url in listOf("A", "B", "A")) {
            bind(this, url)
            runCurrent()
        }
        val image = Any()
        loads[0].complete(Any())
        runCurrent()
        assertNull(surface.current)
        loads[2].complete(image)
        loads[1].complete(Any())
        runCurrent()
        assertEquals(listOf(image), surface.updates)
    }

    /** A failed attempt must be retryable on the next bind but not spin autonomously. */
    @Test
    fun nullResultCanBeRetriedExactlyOncePerNewBinding() = runTest {
        bind(this)
        runCurrent()
        loads.single().complete(null)
        runCurrent()
        assertEquals(1, loads.size)
        assertEquals(emptyList<Any?>(), surface.updates)
        repeat(2) { bind(this) }
        runCurrent()
        val image = Any()
        loads[1].complete(image)
        runCurrent()
        assertSame(image, surface.current)
        assertEquals(2, loads.size)
    }

    /** Both dimensions are part of the key and a changed request clears the old image once. */
    @Test
    fun resizingRequiresANewSampleAndRejectsLateResults() = runTest {
        bind(this)
        runCurrent()
        val first = Any()
        loads.single().complete(first)
        runCurrent()
        bind(this, width = 50)
        runCurrent()
        bind(this, width = 50, height = 40)
        runCurrent()
        loads[1].complete(Any())
        runCurrent()
        assertNull(surface.current)
        val last = Any()
        loads[2].complete(last)
        runCurrent()
        assertEquals(listOf(first, null, last), surface.updates)
    }

    /** A manual clear or placeholder is not evidence that this request already succeeded. */
    @Test
    fun externalChangeInvalidatesTheSuccessfulFastPath() = runTest {
        for (external in listOf(null, Any())) {
            bind(this)
            runCurrent()
            val first = Any()
            loads.last().complete(first)
            runCurrent()
            assertSame(first, surface.current)
            surface.current = external
            bind(this)
            runCurrent()
            assertNull(surface.current)
            loads.last().complete(Any())
            runCurrent()
            surface.clear()
        }
        assertEquals(4, loads.size)
    }

    /** A delayed result cannot overwrite content a caller installed while loading. */
    @Test
    fun externalPlaceholderWinsUntilAnotherExplicitBind() = runTest {
        bind(this)
        runCurrent()
        val external = Any()
        surface.current = external
        loads.single().complete(Any())
        runCurrent()
        assertSame(external, surface.current)
        bind(this)
        runCurrent()
        val image = Any()
        loads[1].complete(image)
        runCurrent()
        assertEquals(listOf(null, image), surface.updates)
    }

    /** A recycled view cancels its subscription without failing another view's shared loader. */
    @Test
    fun recycleBeforeAndAfterDispatchDropsOnlyThisTarget() = runTest {
        bind(this)
        surface.clear()
        runCurrent()
        assertEquals(0, loads.size)
        val shared = CompletableDeferred<Any?>()
        val other = Surface()
        for (view in listOf(surface, other)) {
            view.bind(this, "A", 80, 80) { _, _, _ -> shared.await() }
        }
        runCurrent()
        surface.clear()
        val image = Any()
        shared.complete(image)
        runCurrent()
        assertNull(surface.current)
        assertSame(image, other.current)
        other.clear()
        other.clear()
        assertEquals(listOf(image, null), other.updates)
    }

    /** Empty URLs and non-positive dimensions revoke a pending request without starting a replacement. */
    @Test
    fun invalidBindingsOnlyClearVisibleContent() = runTest {
        bind(this)
        runCurrent()
        bind(this, null)
        bind(this, "  ")
        bind(this, width = 0)
        bind(this, height = -1)
        loads.single().complete(Any())
        runCurrent()
        assertNull(surface.current)
        assertEquals(1, loads.size)
        assertEquals(emptyList<Any?>(), surface.updates)
    }

    /** A cancelled owner scope must not block an identical request from a later lifecycle. */
    @Test
    fun cancellationBeforeDispatchDoesNotPoisonTheRequestKey() = runTest {
        val owner = CoroutineScope(coroutineContext + Job())
        bind(owner)
        owner.cancel()
        runCurrent()
        bind(this)
        runCurrent()
        val image = Any()
        loads.single().complete(image)
        runCurrent()
        assertSame(image, surface.current)
    }

    /** Queue controllable image results in actual dispatch order. */
    private fun bind(scope: CoroutineScope, url: String? = "A", width: Int = 80, height: Int = 80) {
        surface.bind(scope, url, width, height) { actualUrl, actualWidth, actualHeight ->
            assertEquals(url, actualUrl)
            assertEquals(width, actualWidth)
            assertEquals(height, actualHeight)
            CompletableDeferred<Any?>().also(loads::add).await()
        }
    }

    /** Record every display or clear, including redundant ones. */
    private class Surface : ImageBinding<Any>() {
        public override var current: Any? = null
        val updates = mutableListOf<Any?>()

        override fun draw(image: Any?) {
            current = image
            updates.add(image)
        }
    }
}
