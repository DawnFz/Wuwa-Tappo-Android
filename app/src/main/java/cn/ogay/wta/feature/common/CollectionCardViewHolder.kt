package cn.ogay.wta.feature.common

import android.content.Context
import androidx.recyclerview.widget.RecyclerView
import cn.ogay.wta.R
import cn.ogay.wta.core.model.CollectionCardModel
import cn.ogay.wta.core.ui.RemoteImageLoader

/**
 * Shared card binder for the bag and atlas grids. Cards are custom
 * [CollectionCardView]s built from the original 120x141 reference layout
 * instead of generic Material cards.
 */
class CollectionCardViewHolder(
    context: Context,
    private val imageLoader: RemoteImageLoader,
    private val imageRequestPx: Int,
) : RecyclerView.ViewHolder(CollectionCardView(context)) {
    private val card = itemView as CollectionCardView

    init {
        val density = context.resources.displayMetrics.density
        fun dp(value: Float): Int = (value * density + 0.5f).toInt()
        card.layoutParams = RecyclerView.LayoutParams(
            RecyclerView.LayoutParams.MATCH_PARENT,
            RecyclerView.LayoutParams.WRAP_CONTENT,
        ).apply {
            setMargins(dp(5f), dp(4f), dp(5f), dp(10f))
        }
    }

    /** Only the recycle boundary is final; a detached holder may return without binding. */
    fun recycle() = card.recycle()

    fun bind(
        model: CollectionCardModel,
        onClick: (CollectionCardModel) -> Unit,
        onToggleFavorite: ((CollectionCardModel) -> Unit)? = null,
    ) {
        card.bind(model, imageLoader, imageRequestPx, onToggleFavorite)
        card.setOnClickListener { onClick(model) }
    }
}
