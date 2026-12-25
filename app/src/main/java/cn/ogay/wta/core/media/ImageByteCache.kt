package cn.ogay.wta.core.media

import cn.ogay.wta.core.network.HttpTransport
import cn.ogay.wta.core.network.RequestAuth
import cn.ogay.wta.core.network.withAuth
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/** Original image bytes shared across decode sizes. Called on the image store's IO dispatcher. */
internal class ImageByteCache(
    private val cacheDir: File,
    private val transport: HttpTransport,
    private val maxDiskBytes: Long,
) {
    private val inFlightDownloads = ConcurrentHashMap<Pair<Long, String>, CompletableDeferred<ByteArray?>>()
    private val diskMutex = Mutex()
    @Volatile var generation: Long = 0
        private set

    /** A direct byte-cache request belongs to the generation in which it starts. */
    suspend fun <T : Any> load(url: String, decode: (ByteArray) -> T?): T? = load(url, generation, decode)

    /** One owner verifies disk bytes and makes at most one download; waiters decode at their own size. */
    suspend fun <T : Any> load(url: String, expected: Long, decode: (ByteArray) -> T?): T? {
        if (expected != generation) return null
        val key = expected to url
        val flight = CompletableDeferred<ByteArray?>()
        val existing = inFlightDownloads.putIfAbsent(key, flight)
        if (existing != null) return existing.await()?.let(decode)

        var validBytes: ByteArray? = null
        try {
            val file = diskFile(url)
            val cached = readDisk(file, expected)
            if (cached != null) {
                val image = decode(cached)
                if (image != null) {
                    validBytes = cached
                    return image
                }
                ifCurrent(expected) { file.delete() }
            }
            if (expected != generation) return null
            val bytes = download(url) ?: return null
            val image = decode(bytes) ?: return null
            validBytes = bytes
            storeOnDisk(file, bytes, expected)
            return image
        } finally {
            flight.complete(validBytes)
            inFlightDownloads.remove(key, flight)
        }
    }

    /** Serialize both memory and disk commits with clear, never the network or decode itself. */
    suspend fun ifCurrent(expected: Long, commit: () -> Unit) {
        diskMutex.withLock { if (expected == generation) commit() }
    }

    /** Invalidate old downloads even if the disk could only be partly cleared. */
    suspend fun clear(evictDecoded: () -> Unit = {}): Boolean = diskMutex.withLock {
        try {
            clearDiskLocked()
        } finally {
            generation++
            evictDecoded()
        }
    }

    /** Delete only this cache's flat SHA-256 files and their temporary siblings. */
    private fun clearDiskLocked(): Boolean {
        if (Files.isSymbolicLink(cacheDir.toPath())) return false
        if (Files.notExists(cacheDir.toPath())) return true
        val files = cacheDir.listFiles() ?: return false
        var complete = true
        for (file in files) {
            if (!file.isCacheFile(includeTemporary = true)) continue
            if (!file.delete() && file.exists()) complete = false
        }
        return complete
    }

    /** Keep unrelated files, directories and symlinks out of both trimming and clearing. */
    private fun File.isCacheFile(includeTemporary: Boolean): Boolean =
        CACHE_NAME.matches(if (includeTemporary) name.removeSuffix(".tmp") else name) &&
            Files.isRegularFile(toPath(), LinkOption.NOFOLLOW_LINKS)

    /** Bound a damaged file before allocating its contents. */
    private suspend fun readDisk(file: File, expected: Long): ByteArray? = diskMutex.withLock {
        if (expected != generation || !file.isFile) return@withLock null
        if (file.length() !in 1L..MAX_IMAGE_BYTES.toLong()) {
            file.delete()
            return@withLock null
        }
        try {
            file.readBytes().also { file.setLastModified(System.currentTimeMillis()) }
        } catch (_: IOException) {
            null
        }
    }

    /** Download an original image without forwarding session credentials. */
    private suspend fun download(url: String): ByteArray? {
        val httpUrl = url.toHttpUrlOrNull() ?: return null
        val request = Request.Builder()
            .url(httpUrl)
            .withAuth(RequestAuth.None)
            .get()
            .build()
        return try {
            val response = transport.execute(request)
            val bytes = response.body
            if (response.statusCode !in 200..299 || bytes.isEmpty() || bytes.size > MAX_IMAGE_BYTES) {
                null
            } else {
                bytes
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: IOException) {
            null
        }
    }

    /** Cache only verified bytes, keeping the original eviction policy. */
    private suspend fun storeOnDisk(file: File, bytes: ByteArray, expected: Long) {
        if (bytes.size.toLong() > maxDiskBytes) return
        ifCurrent(expected) {
            try {
                if (!cacheDir.exists()) cacheDir.mkdirs()
                val temporary = File(cacheDir, file.name + ".tmp")
                temporary.writeBytes(bytes)
                if (!temporary.renameTo(file)) {
                    file.writeBytes(bytes)
                    temporary.delete()
                }
                file.setLastModified(System.currentTimeMillis())
                trimDiskLocked()
            } catch (_: IOException) {
                // Best-effort disk cache; the decoded bitmap can still be used.
            }
        }
    }

    private fun trimDiskLocked() {
        val files = cacheDir.listFiles()
            ?.filter { it.isCacheFile(includeTemporary = false) }
            ?: return
        var total = files.sumOf { it.length() }
        if (total <= maxDiskBytes) return
        val target = (maxDiskBytes * 9L) / 10L
        for (file in files.sortedBy { it.lastModified() }) {
            if (total <= target) break
            total -= file.length()
            file.delete()
        }
    }

    private fun diskFile(url: String): File = File(cacheDir, hashUrl(url))

    private fun hashUrl(url: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(url.toByteArray(Charsets.UTF_8))
        return digest.joinToString(separator = "") { byte ->
            (byte.toInt() and 0xFF).toString(16).padStart(2, '0')
        }
    }

    private companion object {
        val CACHE_NAME = Regex("[0-9a-f]{64}")
        const val MAX_IMAGE_BYTES = 16 * 1024 * 1024
    }
}
