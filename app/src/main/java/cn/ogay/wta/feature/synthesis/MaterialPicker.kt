package cn.ogay.wta.feature.synthesis

import android.app.Dialog
import android.graphics.Color
import android.view.LayoutInflater
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.appcompat.app.AppCompatActivity
import androidx.core.graphics.drawable.toDrawable
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.SimpleItemAnimator
import cn.ogay.wta.R
import cn.ogay.wta.core.media.ImageStore
import cn.ogay.wta.core.model.CollectionCardModel
import cn.ogay.wta.core.ui.RemoteImageLoader
import cn.ogay.wta.databinding.DialogMaterialPickerBinding
import cn.ogay.wta.databinding.ItemMaterialPickerBinding
import cn.ogay.wta.feature.common.CollectionCardView
import kotlinx.coroutines.CoroutineScope

/** Card artwork and add action for one eligible synthesis material. */
data class MaterialPickerRow(
    val card: CollectionCardModel,
    val canAdd: Boolean,
)

class MaterialPickerAdapter(
    imageStore: ImageStore,
    scope: CoroutineScope,
    private val imageRequestPx: Int,
    private val onAdd: (Int) -> Unit,
) : ListAdapter<MaterialPickerRow, MaterialPickerAdapter.Holder>(DIFF) {
    private val imageLoader = RemoteImageLoader(imageStore, scope)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
        Holder(ItemMaterialPickerBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: Holder, position: Int) {
        holder.bind(getItem(position))
    }

    /** Release the thumbnail when the row enters the pool, including on picker dismissal. */
    override fun onViewRecycled(holder: Holder) {
        holder.recycle()
        super.onViewRecycled(holder)
    }

    inner class Holder(private val binding: ItemMaterialPickerBinding) :
        RecyclerView.ViewHolder(binding.root) {
        private val card = CollectionCardView(binding.root.context).also {
            binding.pickerCardContainer.addView(
                it,
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
            )
        }

        /** Ignore any pending result for the previous material. */
        fun recycle() {
            card.recycle()
        }

        /** Rebind pooled artwork and the card add action from the current draft. */
        fun bind(row: MaterialPickerRow) {
            val context = binding.root.context
            card.bindMaterial(row.card, imageLoader, imageRequestPx)
            card.contentDescription = context.getString(R.string.synthesis_picker_add, row.card.name)
            card.setOnClickListener { onAdd(row.card.assetId) }
            card.isEnabled = row.canAdd
        }
    }

    private companion object {
        val DIFF = object : DiffUtil.ItemCallback<MaterialPickerRow>() {
            override fun areItemsTheSame(oldItem: MaterialPickerRow, newItem: MaterialPickerRow): Boolean =
                oldItem.card.assetId == newItem.card.assetId

            override fun areContentsTheSame(oldItem: MaterialPickerRow, newItem: MaterialPickerRow): Boolean =
                oldItem == newItem
        }
    }
}

/**
 * Material picker with fixed type and rarity filters above a scrolling
 * three-column card grid and a live selected count.
 * Its owner refreshes the current rows on draft or inventory changes; selection
 * lives outside this dialog so it survives an activity recreation.
 */
class MaterialPickerDialog(
    private val activity: AppCompatActivity,
    imageStore: ImageStore,
    private val required: Int,
    private val protectFavorites: Boolean,
    initialTypeIndex: Int,
    typeLabels: List<String>,
    rarityLabels: List<String>,
    private val buildRows: (typeIndex: Int, rarityIndex: Int) -> List<MaterialPickerRow>,
    private val selectedCount: () -> Int,
    private val onAdd: (Int) -> Unit,
    private val onDismissed: (MaterialPickerDialog) -> Unit,
) {
    private val binding = DialogMaterialPickerBinding.inflate(activity.layoutInflater)
    private val dialog = Dialog(activity)
    private val imageRequestPx = activity.resources.getDimensionPixelSize(R.dimen.picker_image_request)
    private val adapter = MaterialPickerAdapter(
        imageStore = imageStore,
        scope = activity.lifecycleScope,
        imageRequestPx = imageRequestPx,
        onAdd = onAdd,
    )
    private var typeIndex = initialTypeIndex
    private var rarityIndex = 0

    init {
        binding.root.setViewTreeLifecycleOwner(activity)
        binding.pickerList.layoutManager = GridLayoutManager(activity, 3)
        binding.pickerList.adapter = adapter
        (binding.pickerList.itemAnimator as? SimpleItemAnimator)?.supportsChangeAnimations = false
        binding.pickerTypeToggle.setItems(typeLabels, typeIndex) { index ->
            typeIndex = index
            refresh()
        }
        binding.pickerRarityToggle.setItems(rarityLabels, 0) { index ->
            rarityIndex = index
            refresh()
        }
        binding.pickerDoneButton.setOnClickListener { dismiss() }
        dialog.setContentView(binding.root)
        dialog.window?.setBackgroundDrawable(Color.TRANSPARENT.toDrawable())
        dialog.setOnDismissListener {
            binding.pickerList.adapter = null
            onDismissed(this)
        }
    }

    fun show() {
        dialog.show()
        val metrics = activity.resources.displayMetrics
        dialog.window?.setLayout(
            (metrics.widthPixels * 0.93f).toInt(),
            (metrics.heightPixels * 0.78f).toInt(),
        )
        refresh()
    }

    fun dismiss() {
        if (dialog.isShowing) dialog.dismiss()
    }

    fun refresh() {
        val rows = buildRows(typeIndex, rarityIndex)
        adapter.submitList(rows)
        binding.pickerEmpty.isVisible = rows.isEmpty()
        binding.pickerCount.text = activity.getString(
            if (protectFavorites) R.string.synthesis_picker_protected else R.string.synthesis_picker_count,
            selectedCount(),
            required,
        )
    }
}
