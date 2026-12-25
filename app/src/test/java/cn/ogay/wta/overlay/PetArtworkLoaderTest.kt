package cn.ogay.wta.overlay

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Test the fallback policy with stand-in decoded layers on the JVM. */
class PetArtworkLoaderTest {
    /** A URL by itself does not imply that the requested layer decoded successfully. */
    @Test
    fun missingEssentialLayerRequestsFullArtOnlyWhenNecessary() = runTest {
        var requests = 0
        val loadFull: suspend () -> String = { requests++; "full" }
        assertNull(PetArtworkLoader.fallback("head", "body", loadFull))
        assertEquals(0, requests)
        assertEquals("full", PetArtworkLoader.fallback(null, "body", loadFull))
        assertEquals("full", PetArtworkLoader.fallback("head", null, loadFull))
        assertEquals("full", PetArtworkLoader.fallback(null, null, loadFull))
        assertEquals(3, requests)
    }
}
