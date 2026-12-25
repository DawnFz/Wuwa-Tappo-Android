package cn.ogay.wta.core.ui

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.lang.ref.WeakReference

/** One UI-thread target. Key equality coalesces requests; only the original subscription may draw. */
internal abstract class ImageBinding<T : Any> {
    protected abstract val current: Any?
    private var request: Request<T>? = null

    /** A null image removes all content, including any placeholder installed by a different binder. */
    protected abstract fun draw(image: T?)

    /** Empty bindings revoke ownership; failed and externally cleared images can be requested again. */
    fun bind(
        scope: CoroutineScope,
        url: String?,
        width: Int,
        height: Int,
        load: suspend (String, Int, Int) -> T?,
    ) {
        if (url.isNullOrBlank() || width <= 0 || height <= 0) return clear()
        if (request?.matches(url, width, height, current) == true) return
        clear()
        val next = Request(this, url, width, height)
        request = next
        next.start(scope, load)
    }

    /** Drop the subscription before clearing the view, even if it has no drawable yet. */
    fun clear() {
        request?.cancel()
        request = null
        if (current != null) draw(null)
    }

    /** Never keep a recycled target alive while the shared store finishes an outstanding load. */
    private class Request<T : Any>(
        binding: ImageBinding<T>,
        private val url: String,
        private val width: Int,
        private val height: Int,
    ) {
        private val receiver = WeakReference(binding)
        private var displayed: WeakReference<T>? = null
        private var job: Job? = null

        /** A drawable from some other source is not a successful result of this request. */
        fun matches(url: String, width: Int, height: Int, current: Any?): Boolean {
            if (url != this.url || width != this.width || height != this.height) return false
            return if (current == null) job?.isActive == true else displayed?.get() === current
        }

        /** Cancelling a store owner would also fail other views waiting on its shared download. */
        fun cancel() = receiver.clear()

        /** Skip work revoked before dispatch and ignore a result revoked while suspended, even after A → B → A. */
        fun start(scope: CoroutineScope, load: suspend (String, Int, Int) -> T?) {
            job = scope.launch {
                if (receiver.get() == null) return@launch
                val image = load(url, width, height) ?: return@launch
                val target = receiver.get() ?: return@launch
                if (!isActive || target.current != null) return@launch
                displayed = WeakReference(image)
                target.draw(image)
            }
        }
    }
}
