package cn.ogay.wta.core.media

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import cn.ogay.wta.core.network.HttpTransport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Shared image cache: memory LRU for decoded bitmaps, a disk cache for the
 * original downloads, per-URL download deduplication and sampled decoding.
 * All decoding and network IO happens off the main thread.
 */
class ImageStore(
    cacheDir: File,
    transport: HttpTransport,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    maxMemoryBytes: Int = DEFAULT_MAX_MEMORY_BYTES,
    maxDiskBytes: Long = DEFAULT_MAX_DISK_BYTES,
) {
    private val memoryCache = object : LruCache<String, Bitmap>(maxOf(1, maxMemoryBytes / 1024)) {
        override fun sizeOf(key: String, value: Bitmap): Int =
            maxOf(1, value.byteCount / 1024)
    }
    private val inFlightDecodes = ConcurrentHashMap<String, CompletableDeferred<Bitmap?>>()
    private val source = ImageByteCache(cacheDir, transport, maxDiskBytes)

    suspend fun load(
        url: String,
        requestedWidth: Int,
        requestedHeight: Int,
    ): Bitmap? {
        require(requestedWidth > 0 && requestedHeight > 0) {
            "requested size must be positive"
        }
        // A request submitted after a clear must not join a previous decode of the same image.
        val generation = source.generation
        val key = "$generation:$url@${requestedWidth}x${requestedHeight}"
        memoryCache.get(key)?.let { return it }

        val deferred = CompletableDeferred<Bitmap?>()
        val existing = inFlightDecodes.putIfAbsent(key, deferred)
        if (existing != null) return existing.await()

        try {
            val bitmap = withContext(ioDispatcher) {
                source.load(url, generation) { decodeSampled(it, requestedWidth, requestedHeight) }
            }
            if (bitmap != null) {
                source.ifCurrent(generation) { memoryCache.put(key, bitmap) }
            }
            deferred.complete(bitmap)
            return bitmap
        } catch (cancelled: CancellationException) {
            deferred.complete(null)
            throw cancelled
        } catch (_: Exception) {
            deferred.complete(null)
            return null
        } finally {
            inFlightDecodes.remove(key, deferred)
        }
    }

    /** Evict downloads and decoded images without recycling bitmaps still displayed by views. */
    suspend fun clear(): Boolean = withContext(ioDispatcher) { source.clear(::clearMemory) }

    fun clearMemory() {
        memoryCache.evictAll()
    }

    private fun decodeSampled(bytes: ByteArray, requestedWidth: Int, requestedHeight: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val options = BitmapFactory.Options().apply {
            inSampleSize = ImageSampling.calculateInSampleSize(
                width = bounds.outWidth,
                height = bounds.outHeight,
                requestedWidth = requestedWidth,
                requestedHeight = requestedHeight,
            )
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    }

    private companion object {
        const val DEFAULT_MAX_MEMORY_BYTES = 20 * 1024 * 1024
        const val DEFAULT_MAX_DISK_BYTES = 64L * 1024 * 1024
    }
}
