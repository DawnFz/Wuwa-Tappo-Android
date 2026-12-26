package cn.ogay.wta.feature.common

import android.graphics.Color
import android.view.ViewGroup
import androidx.annotation.StringRes
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.toDrawable
import cn.ogay.wta.R
import cn.ogay.wta.core.model.AssetType
import cn.ogay.wta.core.model.ChestReward
import cn.ogay.wta.core.ui.RemoteImageLoader
import cn.ogay.wta.databinding.DialogChestRewardBinding
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.text.NumberFormat
import java.util.Locale

/** Displays a confirmed chest reward with a one-shot rarity burst animation. */
class ChestRewardDialog(
    private val activity: AppCompatActivity,
    private val imageLoader: RemoteImageLoader,
    private val onDismissed: () -> Unit,
) {
    private var activeDialog: AlertDialog? = null

    fun show(reward: ChestReward, animate: Boolean) {
        val binding = DialogChestRewardBinding.inflate(activity.layoutInflater)
        binding.chestRewardBadge.setText(badgeLabelRes(reward))
        val rarityTint = ContextCompat.getColorStateList(activity, CollectionLabels.rarityColorRes(reward.rarity))
        binding.chestRewardFrame.backgroundTintList = rarityTint
        binding.chestRewardName.text = reward.name?.takeIf { it.isNotBlank() }
            ?: activity.getString(R.string.chest_reward_unknown_name, reward.assetId)
        val typeLabel = activity.getString(CollectionLabels.typeLabelRes(reward.type))
        val rarityLabel = activity.getString(CollectionLabels.rarityLabelRes(reward.rarity))
        val costText = NumberFormat.getIntegerInstance(Locale.US).format(reward.clickConsume)
        binding.chestRewardMeta.text = activity.getString(R.string.chest_reward_meta, typeLabel, rarityLabel, costText)

        val imageSize = activity.resources.getDimensionPixelSize(R.dimen.dialog_image_request)
        if (!reward.imageUrl.isNullOrBlank()) {
            imageLoader.bind(binding.chestRewardImage, reward.imageUrl, imageSize, imageSize)
        } else {
            binding.chestRewardImage.setImageResource(R.drawable.ic_chest_closed)
        }

        val dialog = MaterialAlertDialogBuilder(activity)
            .setView(binding.root)
            .create()
        dialog.window?.setBackgroundDrawable(Color.TRANSPARENT.toDrawable())
        binding.chestRewardAccept.setOnClickListener { dialog.dismiss() }
        dialog.setOnDismissListener {
            binding.chestRewardReveal.stop()
            RemoteImageLoader.clear(binding.chestRewardImage)
            if (activeDialog === dialog) {
                activeDialog = null
                onDismissed()
            }
        }
        activeDialog?.setOnDismissListener(null)
        activeDialog?.dismiss()
        activeDialog = dialog
        dialog.show()
        dialog.window?.setLayout(
            (activity.resources.displayMetrics.widthPixels * 0.86f).toInt(),
            ViewGroup.LayoutParams.WRAP_CONTENT,
        )
        if (animate) {
            binding.chestRewardReveal.post {
                if (dialog.isShowing) {
                    binding.chestRewardReveal.play(binding.chestRewardFrame, reward.rarity)
                }
            }
        }
    }

    fun dismiss() {
        val current = activeDialog ?: return
        activeDialog = null
        current.setOnDismissListener(null)
        current.dismiss()
    }

    companion object {
        @StringRes
        fun badgeLabelRes(reward: ChestReward): Int = when (reward.isDuplicate) {
            true -> R.string.chest_reward_duplicate
            null -> R.string.chest_reward_obtained
            false -> when (reward.type) {
                AssetType.CHARACTER_SKIN -> R.string.chest_reward_new_character
                AssetType.ACCESSORY -> R.string.chest_reward_new_accessory
                AssetType.EMOTE -> R.string.chest_reward_new_emote
                null -> R.string.chest_reward_new
            }
        }
    }
}
