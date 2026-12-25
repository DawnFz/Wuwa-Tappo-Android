package cn.ogay.wta.core.ui

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/** Count decoder invocations on cold and warm resources with a JVM stand-in for Android resources. */
class LocalArtCacheTest {
    /** The first wave can race on a resource, but only one background decode can publish it. */
    @Test
    fun coldWaveDecodesOnceAndWarmBindingsReuseIt() = runBlocking {
        val caller = Thread.currentThread()
        val calls = AtomicInteger()
        val cache = LocalArtCache { _: Unit, _: Int ->
            assertFalse(Thread.currentThread() === caller)
            calls.incrementAndGet()
            Any()
        }
        val cold = List(32) { async { cache.load(Unit, 1) } }.awaitAll()
        val first = requireNotNull(cold.first())
        cold.forEach { assertSame(first, it) }
        assertEquals(1, calls.get())
        repeat(100) { assertSame(first, cache.load(Unit, 1)) }
        assertEquals(1, calls.get())
        assertFalse(cache.load(Unit, 2) === first)
        assertEquals(2, calls.get())
    }

    /** A missing decode must not permanently poison the entry. */
    @Test
    fun nullEntryCanBeLoadedAgain() = runBlocking {
        val calls = AtomicInteger()
        val art = Any()
        val cache = LocalArtCache { _: Unit, _: Int -> if (calls.incrementAndGet() == 1) null else art }
        assertNull(cache.load(Unit, 1))
        assertSame(art, cache.load(Unit, 1))
        assertSame(art, cache.load(Unit, 1))
        assertEquals(2, calls.get())
    }
}
