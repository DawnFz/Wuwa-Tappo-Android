package cn.ogay.wta.feature.common

import android.graphics.Color
import android.view.ViewGroup
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.graphics.drawable.toDrawable
import cn.ogay.wta.R
import cn.ogay.wta.core.model.AssetType
import cn.ogay.wta.core.model.CollectionCardModel
import cn.ogay.wta.core.ui.RemoteImageLoader
import cn.ogay.wta.databinding.DialogItemBinding
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/** Shared item detail dialog for the bag and atlas. */
class CollectionItemDialog(
    private val activity: AppCompatActivity,
    private val imageLoader: RemoteImageLoader,
    private val onUse: (CollectionCardModel) -> Unit,
    private val onViewed: (Int) -> Unit,
    private val onToggleFavorite: (CollectionCardModel) -> Unit,
) {
    private var activeDialog: AlertDialog? = null

    fun show(model: CollectionCardModel) {
        val binding = DialogItemBinding.inflate(activity.layoutInflater)
        val typeLabel = activity.getString(CollectionLabels.typeLabelRes(model.type))
        val rarityLabel = activity.getString(CollectionLabels.rarityLabelRes(model.rarity))
        binding.itemDialogName.text = model.name
        binding.itemDialogMeta.text = if (model.owned) {
            activity.getString(
                R.string.item_dialog_meta_owned,
                typeLabel,
                rarityLabel,
                model.quantity ?: 0,
            )
        } else {
            activity.getString(R.string.item_dialog_meta_unowned, typeLabel, rarityLabel)
        }

        val imageSize = activity.resources.getDimensionPixelSize(R.dimen.dialog_image_request)
        imageLoader.bind(binding.itemDialogImage, model.imageUrl, imageSize, imageSize)

        val useEnabled = model.owned && model.type != null &&
            !(model.equipped && model.type == AssetType.CHARACTER_SKIN)
        binding.itemDialogUse.isEnabled = useEnabled
        binding.itemDialogUse.text = when {
            model.equipped && useEnabled ->
                activity.getString(R.string.item_dialog_unequip)

            model.equipped -> activity.getString(R.string.item_equipped)
            else -> activity.getString(R.string.item_dialog_use)
        }

        binding.itemDialogFavorite.isEnabled = model.owned
        binding.itemDialogFavorite.text = if (model.favorite) {
            activity.getString(R.string.item_dialog_unfavorite)
        } else {
            activity.getString(R.string.item_dialog_favorite)
        }

        val dialog = MaterialAlertDialogBuilder(activity)
            .setView(binding.root)
            .create()
        dialog.window?.setBackgroundDrawable(Color.TRANSPARENT.toDrawable())
        binding.itemDialogUse.setOnClickListener {
            dialog.dismiss()
            onUse(model)
        }
        binding.itemDialogFavorite.setOnClickListener {
            dialog.dismiss()
            onToggleFavorite(model)
        }
        binding.itemDialogClose.setOnClickListener { dialog.dismiss() }
        dialog.setOnDismissListener {
            RemoteImageLoader.clear(binding.itemDialogImage)
            if (activeDialog === dialog) activeDialog = null
        }
        activeDialog?.dismiss()
        activeDialog = dialog
        dialog.show()
        if (model.owned) onViewed(model.assetId)
        dialog.window?.setLayout(
            (activity.resources.displayMetrics.widthPixels * 0.90f).toInt(),
            ViewGroup.LayoutParams.WRAP_CONTENT,
        )
    }
}
