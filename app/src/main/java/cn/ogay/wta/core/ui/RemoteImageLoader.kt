package cn.ogay.wta.core.ui

import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.widget.ImageView
import cn.ogay.wta.R
import cn.ogay.wta.core.media.ImageStore
import kotlinx.coroutines.CoroutineScope

/** Binds sampled images from the shared [ImageStore] into recycled ImageViews on the main thread. */
class RemoteImageLoader(
    imageStore: ImageStore,
    private val scope: CoroutineScope,
) {
    private val load = imageStore::load

    /** Reuse one target across rebindings without retaining the view in the loading coroutine. */
    fun bind(view: ImageView, url: String?, requestedWidth: Int, requestedHeight: Int) {
        target(view).bind(scope, url, requestedWidth, requestedHeight, load)
    }

    /** ImageView can reuse a BitmapDrawable when setImageBitmap changes the bitmap it wraps. */
    private class Target(private val view: ImageView) : ImageBinding<Bitmap>() {
        override val current: Any?
            get() = view.drawable?.let { (it as? BitmapDrawable)?.bitmap ?: it }

        override fun draw(image: Bitmap?) {
            if (view.getTag(R.id.tag_remote_image) !== this) return
            if (image == null) view.setImageDrawable(null) else view.setImageBitmap(image)
        }
    }

    companion object {
        /** Revoke a recycled view's pending delivery and remove its old content immediately. */
        fun clear(view: ImageView) = target(view).clear()

        /** The keyed tag is independent of the caller's default tag and survives transient detaches. */
        private fun target(view: ImageView): Target = view.getTag(R.id.tag_remote_image) as? Target
            ?: Target(view).also { view.setTag(R.id.tag_remote_image, it) }
    }
}
