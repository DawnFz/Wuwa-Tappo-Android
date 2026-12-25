package cn.ogay.wta.feature.bag

import android.widget.TextView
import androidx.core.view.isVisible
import cn.ogay.wta.R
import cn.ogay.wta.databinding.ItemBagHeaderBinding
import cn.ogay.wta.feature.common.CollectionFilterChips
import cn.ogay.wta.feature.common.bindFilterToggle

/** Paper filter chips scoped to the bag header. Options are resolved off the UI thread. */
internal class BagFilterBar(
    private val binding: ItemBagHeaderBinding,
    private val onQuery: (BagQuery) -> Unit,
) {
    private val context = binding.root.context
    private val chips = CollectionFilterChips(binding.bagFilterRole, binding.bagFilterSeries, binding.bagFilterRarity)

    /** Rebind the whole query so hidden filters from another category cannot remain active. */
    fun bind(model: BagHeaderModel) = with(binding) {
        val query = model.query
        val base = BagQuery(query.category)
        val recent = query.category == BagCategory.RECENT
        bagFilters.isVisible = !recent
        bagClearFilters.isVisible = !recent && query.firstPage() != base
        bagClearFilters.setOnClickListener { onQuery(base) }
        bagClearNew.isVisible = recent && model.unreadCount > 0
        bagClearNew.text = context.getString(R.string.bag_clear_new, model.unreadCount)
        bagEmoteScopes.isVisible = query.category == BagCategory.EMOTE
        if (recent) return@with
        if (bagEmoteScopes.isVisible) {
            scope(bagExclusive, query, EmoteScope.EXCLUSIVE)
            scope(bagAvailable, query, EmoteScope.AVAILABLE)
        }
        bagFavoritesOnly.bindFilterToggle(query.favoritesOnly) {
            onQuery(query.copy(favoritesOnly = !query.favoritesOnly).firstPage())
        }
        chips.bind(
            model.options, query.roleId, query.seriesCode, query.rarity,
            onRole = { onQuery(query.copy(roleId = it, scope = EmoteScope.ALL).firstPage()) },
            onSeries = { onQuery(query.copy(seriesCode = it).firstPage()) },
            onRarity = { onQuery(query.copy(rarity = it).firstPage()) },
        )
    }

    /** An exact role and the current character shortcuts are mutually exclusive. */
    private fun scope(view: TextView, query: BagQuery, choice: EmoteScope) {
        val active = query.scope == choice
        view.bindFilterToggle(active) {
            onQuery(query.copy(roleId = null, scope = if (active) EmoteScope.ALL else choice).firstPage())
        }
    }
}
