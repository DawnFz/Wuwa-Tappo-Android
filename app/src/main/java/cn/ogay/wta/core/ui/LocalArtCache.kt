package cn.ogay.wta.core.ui

import android.content.res.Resources
import android.graphics.BitmapFactory
import android.view.View
import androidx.lifecycle.findViewTreeLifecycleOwner
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap

/** Only for the fixed set of bundled nodpi masks, card frames and pet controls, never remote game artwork. */
internal class LocalArtCache<S, T : Any>(private val decode: (S, Int) -> T?) {
    private val cache = ConcurrentHashMap<Int, T?>()

    /** A hot bind needs neither a coroutine nor a decode. */
    operator fun get(resource: Int): T? = cache[resource]

    /** Only a fixed nodpi resource ID is cached, never the caller or the decode source. */
    suspend fun load(source: S, resource: Int): T? {
        cache[resource]?.let { return it }
        return withContext(Dispatchers.Default) {
            try {
                cache.computeIfAbsent(resource) { decode(source, it) }
            } catch (_: Resources.NotFoundException) {
                null
            }
        }
    }
}

/** Plain bundled bitmaps share one cache, including cards using the same image as both plate and mask. */
internal val bundledArt = LocalArtCache { resources: Resources, id -> BitmapFactory.decodeResource(resources, id) }

/** Share cold decodes across new slots without blocking measurement or drawing. */
internal fun <T : Any> LocalArtCache<Resources, T>.bindTo(view: View, resource: Int, onReady: (T) -> Unit) {
    this[resource]?.let {
        onReady(it)
        return
    }
    val source = view.context.applicationContext.resources
    view.findViewTreeLifecycleOwner()?.lifecycleScope?.launch {
        val result = load(source, resource)
        if (view.isAttachedToWindow && result != null) onReady(result)
    }
}

/** WindowManager views have no lifecycle owner. Cancel the returned job on detach. */
internal fun <V : View, T : Any> V.bindWindowArt(
    load: suspend (Resources) -> T?, show: V.(T) -> Unit,
): Job {
    val target = WeakReference(this)
    val source = context.applicationContext.resources
    return CoroutineScope(Dispatchers.Main.immediate).launch {
        val art = load(source) ?: return@launch
        val view = target.get()?.takeIf { it.isAttachedToWindow } ?: return@launch
        view.show(art)
        view.invalidate()
    }
}
