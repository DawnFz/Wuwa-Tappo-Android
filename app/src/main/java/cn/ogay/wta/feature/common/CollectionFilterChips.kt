package cn.ogay.wta.feature.common

import android.widget.TextView
import androidx.annotation.StringRes
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import cn.ogay.wta.R
import cn.ogay.wta.core.model.CollectionFilterOptions
import cn.ogay.wta.core.model.Rarity
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/** Use the same raised gold selection as the existing paper buttons. */
internal fun TextView.bindFilterToggle(active: Boolean, action: () -> Unit) {
    isSelected = active
    setOnClickListener { action() }
}

/** Role, series and rarity selectors shared by the atlas and bag. */
internal class CollectionFilterChips(
    private val role: TextView,
    private val series: TextView,
    private val rarity: TextView,
) {
    /** Hide selectors not represented by the category while keeping stale choices clearable. */
    fun bind(
        options: CollectionFilterOptions,
        roleId: Int?,
        seriesCode: String?,
        tier: Rarity?,
        onRole: (Int?) -> Unit,
        onSeries: (String?) -> Unit,
        onRarity: (Rarity?) -> Unit,
    ) {
        role.choices(R.string.atlas_filter_role, options.roles, roleId, onRole)
        series.choices(R.string.atlas_filter_series, options.series, seriesCode, onSeries)
        val labels = options.rarities.map { it to rarity.context.getString(CollectionLabels.rarityLabelRes(it)) }
        rarity.choices(R.string.atlas_filter_rarity, labels, tier, onRarity)
    }

    /** A single choice dialog for typed role, series and rarity keys, with a clear option. */
    private fun <T : Any> TextView.choices(
        @StringRes titleRes: Int,
        entries: List<Pair<T, String>>,
        selected: T?,
        onChosen: (T?) -> Unit,
    ) {
        isVisible = entries.isNotEmpty() || selected != null
        if (!isVisible) return
        val title = context.getString(titleRes)
        val label = entries.firstOrNull { it.first == selected }?.second ?: selected?.toString()
        val all = context.getString(R.string.atlas_filter_all_option)
        text = label ?: title
        contentDescription = context.getString(R.string.atlas_filter_chip_description, title, label ?: all)
        bindFilterToggle(selected != null) {
            val labels = listOf(all) + entries.map { it.second }
            val checked = entries.indexOfFirst { it.first == selected } + 1
            MaterialAlertDialogBuilder(context)
                .setBackground(ContextCompat.getDrawable(context, R.drawable.bg_dialog))
                .setTitle(context.getString(R.string.atlas_filter_dialog_title, title))
                .setSingleChoiceItems(labels.toTypedArray(), checked) { dialog, which ->
                    dialog.dismiss()
                    onChosen(entries.getOrNull(which - 1)?.first)
                }
                .setNegativeButton(R.string.action_cancel, null)
                .show()
        }
    }
}
