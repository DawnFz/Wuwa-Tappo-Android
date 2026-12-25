package cn.ogay.wta.core.media

import cn.ogay.wta.core.network.HttpResponseData
import cn.ogay.wta.core.network.HttpTransport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import okhttp3.Headers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Exercises disk persistence, decode failures and download sharing without Android bitmaps. */
class ImageByteCacheTest {
    @get:Rule val directory = TemporaryFolder()
    private val url = "https://cdn.example/art.png"
    private var calls = 0
    private var response = "image"
    private var pause: CompletableDeferred<Unit>? = null
    private val cache by lazy {
        ImageByteCache(directory.root, HttpTransport {
            calls++
            pause?.await()
            HttpResponseData(200, Headers.Builder().build(), response.toByteArray())
        }, 1024L)
    }

    /** Simulate a platform decoder rejecting an invalid payload. */
    private fun decode(bytes: ByteArray): String? = bytes.decodeToString().takeIf { it == "image" }

    /** Rejecting a non-empty HTTP 200 body must not poison the next attempt. */
    @Test
    fun invalidNetworkBytesAreNotStored() = runTest {
        response = "not an image"
        assertNull(cache.load(url, ::decode))
        assertEquals(1, calls)
        assertTrue(directory.root.listFiles().orEmpty().isEmpty())
        response = "image"
        assertEquals("image", cache.load(url, ::decode))
        assertEquals(2, calls)
    }

    /** Clear only cache-owned files, even when foreign data exceeds the eviction budget. */
    @Test
    fun clearAndTrimLeaveOtherFilesAndDirectoriesAlone() = runTest {
        assertEquals("image", cache.load(url, ::decode))
        val original = directory.root.listFiles()!!.single()
        val temporary = directory.newFile(original.name + ".tmp")
        val unrelated = directory.newFile("session.json").apply { writeText("x".repeat(2048)) }
        val unrelatedTemp = directory.newFile("other.tmp")
        val nested = directory.newFolder("a".repeat(64)).resolve("nested").apply { writeText("keep") }
        assertTrue(cache.clear())
        assertTrue(!original.exists() && !temporary.exists())
        assertEquals("image", cache.load(url, ::decode))
        assertTrue(original.isFile)
        assertEquals(2, calls)
        assertEquals(2048L, unrelated.length())
        assertTrue(unrelatedTemp.isFile)
        assertEquals("keep", nested.readText())
    }

    /** An old owner must not replace a fresh download, or its decoded memory entry, after clear. */
    @Test
    fun clearSeparatesGenerationsEvenForTheSameUrl() = runTest {
        val gate = CompletableDeferred<Unit>()
        pause = gate
        val oldGeneration = cache.generation
        var decoded: String? = "cached"
        val old = async {
            val value = cache.load(url, oldGeneration) { it.decodeToString() }
            cache.ifCurrent(oldGeneration) { decoded = value }
        }
        testScheduler.runCurrent()
        assertEquals(1, calls)
        assertTrue(cache.clear { decoded = null })
        assertNull(decoded)
        assertNull(cache.load(url, oldGeneration, ::decode))
        assertEquals(1, calls)

        pause = null
        response = "fresh"
        val fresh = async { cache.load(url) { it.decodeToString() } }
        testScheduler.runCurrent()
        assertTrue(fresh.isCompleted)
        assertEquals("fresh", fresh.await())
        cache.ifCurrent(cache.generation) { decoded = "fresh" }
        response = "old"
        gate.complete(Unit)
        old.await()
        assertEquals("fresh", decoded)
        assertEquals("fresh", cache.load(url) { it.decodeToString() })
        assertEquals(2, calls)
    }

    /** A missing directory is already clean; an inaccessible directory is not a successful clear. */
    @Test
    fun clearEvictsMemoryEvenWhenTheCacheDirectoryIsInvalid() = runTest {
        val location = directory.root.resolve("images")
        val store = ImageByteCache(location, HttpTransport { error("Unexpected download") }, 1024L)
        assertTrue(store.clear())
        location.writeText("do not delete")
        var evicted = false
        assertTrue(!store.clear { evicted = true })
        assertTrue(evicted)
        assertEquals("do not delete", location.readText())
    }

    /** Requests of different decode sizes must share a single replacement for a corrupt file. */
    @Test
    fun damagedDiskHitIsReplacedOnceAndThenReusable() = runTest {
        assertEquals("image", cache.load(url, ::decode))
        directory.root.listFiles()!!.single().writeText("damaged")
        val gate = CompletableDeferred<Unit>()
        pause = gate
        val readers = List(4) { size -> async { cache.load(url) { decode(it)?.plus(size) } } }
        testScheduler.runCurrent()
        gate.complete(Unit)
        assertEquals(List(4) { "image$it" }, readers.awaitAll())
        assertEquals("image", cache.load(url, ::decode))
        assertEquals(2, calls)
    }
}
