package cn.ogay.wta.core.data

import cn.ogay.wta.core.model.Catalog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class FileCatalogCacheTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    @Test
    fun writesAndReadsCatalogAtomically() = runTest {
        val cache = cache()
        val catalog = Catalog(
            fetchedAtEpochMs = 42L,
            assetsHost = "https://cdn.example",
        )

        cache.write(catalog)
        val read = cache.read()

        assertEquals(catalog, read)
    }

    @Test
    fun ignoresCorruptOrDifferentSchemaFiles() = runTest {
        val cache = cache()
        val file = temporaryFolder.newFile("catalog.json")
        file.writeText("not json")
        assertNull(cache.read())

        file.writeText(
            json.encodeToString(
                Catalog.serializer(),
                Catalog(
                    schemaVersion = Catalog.CURRENT_SCHEMA_VERSION + 1,
                    fetchedAtEpochMs = 1L,
                    assetsHost = "https://cdn.example",
                ),
            ),
        )
        assertNull(cache.read())
    }

    private fun cache(): FileCatalogCache {
        return FileCatalogCache(
            file = File(temporaryFolder.root, "catalog.json"),
            json = json,
            ioDispatcher = Dispatchers.Unconfined,
        )
    }
}
