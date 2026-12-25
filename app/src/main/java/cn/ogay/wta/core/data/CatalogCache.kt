package cn.ogay.wta.core.data

import cn.ogay.wta.core.model.Catalog
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Best-effort persistent cache for the public catalog. */
interface CatalogCache {
    suspend fun read(): Catalog?

    suspend fun write(catalog: Catalog)
}

/**
 * JSON file cache. Reads reject corrupt data and older schema versions; writes
 * replace the file via a temporary file.
 */
class FileCatalogCache(
    private val file: File,
    private val json: Json,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : CatalogCache {
    override suspend fun read(): Catalog? = withContext(ioDispatcher) {
        if (!file.isFile) return@withContext null
        try {
            val decoded = json.decodeFromString(Catalog.serializer(), file.readText())
            if (decoded.schemaVersion != Catalog.CURRENT_SCHEMA_VERSION) null else decoded
        } catch (error: Exception) {
            null
        }
    }

    override suspend fun write(catalog: Catalog) {
        withContext(ioDispatcher) {
            try {
                val parent = file.parentFile
                if (parent != null && !parent.exists()) {
                    parent.mkdirs()
                }
                val temporary = File(file.parentFile, file.name + ".tmp")
                temporary.writeText(json.encodeToString(Catalog.serializer(), catalog))
                Files.move(
                    temporary.toPath(),
                    file.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (_: Exception) {
                // The catalog cache is an optimisation; the remote result remains usable.
            }
        }
    }
}
