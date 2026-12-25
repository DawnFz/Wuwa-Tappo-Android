package cn.ogay.wta.feature.atlas

import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import cn.ogay.wta.R
import cn.ogay.wta.app.MainViewModel
import cn.ogay.wta.core.media.ImageStore
import cn.ogay.wta.core.ui.RemoteImageLoader
import cn.ogay.wta.databinding.PageAtlasBinding
import cn.ogay.wta.feature.common.CollectionItemDialog
import cn.ogay.wta.feature.common.observeVisiblePage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn

/** Retain the query in the view model and submit rows only while this tab is visible. */
class AtlasPageController(
    activity: AppCompatActivity,
    private val binding: PageAtlasBinding,
    private val viewModel: MainViewModel,
    imageStore: ImageStore,
    visible: Flow<Boolean>,
) {
    private val scope = activity.lifecycleScope
    private val itemDialog = CollectionItemDialog(
        activity = activity,
        imageLoader = RemoteImageLoader(imageStore, scope),
        onUse = viewModel::useItem,
        onViewed = viewModel::markRead,
        onToggleFavorite = viewModel::toggleFavorite,
    )
    private val adapter = AtlasAdapter(
        imageStore = imageStore,
        scope = scope,
        imageRequestPx = activity.resources.getDimensionPixelSize(R.dimen.collection_image_request),
        onCategorySelected = { updateFilters(viewModel.atlasFilters.value.forCategory(it)) },
        onFilter = { next ->
            // A late callback from the outgoing header must not switch the user back to that tab.
            if (next.category == viewModel.atlasFilters.value.category) updateFilters(next)
        },
        onToggleRarity = { viewModel.showAtlas(viewModel.atlasFilters.value.toggled(it)) },
        onLoadMore = { viewModel.showAtlas(viewModel.atlasFilters.value.more()) },
        onItemClick = itemDialog::show,
        onToggleFavorite = viewModel::toggleFavorite,
    )

    init {
        adapter.stateRestorationPolicy = RecyclerView.Adapter.StateRestorationPolicy.PREVENT_WHEN_EMPTY
        binding.atlasRecycler.layoutManager = GridLayoutManager(activity, 3).apply {
            spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
                override fun getSpanSize(position: Int): Int =
                    if (adapter.currentList.getOrNull(position) is AtlasRow.Card) 1 else 3
            }
        }
        binding.atlasRecycler.adapter = adapter
        activity.observeVisiblePage(visible) {
            combine(
                viewModel.catalogIndex, viewModel.collectionState, viewModel.profile, viewModel.atlasFilters,
            ) { index, state, profile, filters ->
                if (index == null) emptyList() else AtlasRowBuilder.build(index, state, profile, filters)
            }.flowOn(Dispatchers.Default).collect { rows -> adapter.submitList(rows) }
        }
    }

    /** Only a filter change resets the scroll position, not folding or loading another page. */
    private fun updateFilters(next: AtlasFilterState) {
        if (next == viewModel.atlasFilters.value) return
        viewModel.showAtlas(next)
        binding.atlasRecycler.scrollToPosition(0)
    }
}
