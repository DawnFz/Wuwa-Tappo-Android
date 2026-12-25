package cn.ogay.wta.feature.common

import android.app.Dialog
import android.graphics.Color
import android.view.ViewGroup
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.toDrawable
import androidx.core.view.isVisible
import cn.ogay.wta.R
import cn.ogay.wta.databinding.DialogConfirmBinding
import cn.ogay.wta.databinding.DialogPresetActionsBinding

/**
 * Paper-styled "preset actions" dialog. Replaces the unstyled framework
 * AlertDialog with the same rounded paper surface used by the item dialog.
 */
class PresetActionDialog(
    private val activity: AppCompatActivity,
) {
    private var activeDialog: Dialog? = null

    fun show(
        subtitle: String,
        onApply: () -> Unit,
        onUpdate: () -> Unit,
        onDelete: () -> Unit,
    ) {
        val binding = DialogPresetActionsBinding.inflate(activity.layoutInflater)
        binding.presetDialogSubtitle.text = subtitle
        binding.presetDialogSubtitle.isVisible = subtitle.isNotBlank()

        val dialog = Dialog(activity)
        dialog.setContentView(binding.root)
        dialog.window?.setBackgroundDrawable(Color.TRANSPARENT.toDrawable())
        binding.presetDialogApply.setOnClickListener {
            dialog.dismiss()
            onApply()
        }
        binding.presetDialogUpdate.setOnClickListener {
            dialog.dismiss()
            onUpdate()
        }
        binding.presetDialogDelete.setOnClickListener {
            dialog.dismiss()
            onDelete()
        }
        binding.presetDialogCancel.setOnClickListener { dialog.dismiss() }
        dialog.setOnDismissListener {
            if (activeDialog === dialog) activeDialog = null
        }
        activeDialog?.dismiss()
        activeDialog = dialog
        dialog.show()
        dialog.window?.setLayout(
            (activity.resources.displayMetrics.widthPixels * DIALOG_WIDTH_FRACTION).toInt(),
            ViewGroup.LayoutParams.WRAP_CONTENT,
        )
    }

    private companion object {
        const val DIALOG_WIDTH_FRACTION = 0.86f
    }
}

/** Paper-styled confirmation dialog shared by destructive preset actions. */
class TappoConfirmDialog(
    private val activity: AppCompatActivity,
) {
    private var activeDialog: Dialog? = null

    /** Rotation and lifecycle cleanup dismiss the window without cancelling the pending request. */
    fun dismiss() {
        activeDialog?.dismiss()
        activeDialog = null
    }

    fun show(
        title: String,
        message: String,
        confirmLabel: String,
        danger: Boolean = false,
        rememberLabel: String? = null,
        onCancel: () -> Unit = {},
        onConfirm: (Boolean) -> Unit,
    ) {
        val binding = DialogConfirmBinding.inflate(activity.layoutInflater)
        binding.confirmDialogTitle.text = title
        binding.confirmDialogMessage.text = message
        binding.confirmDialogConfirm.text = confirmLabel
        binding.confirmDialogRemember.isVisible = rememberLabel != null
        binding.confirmDialogRemember.text = rememberLabel
        if (danger) {
            binding.confirmDialogConfirm.setTextColor(
                ContextCompat.getColor(activity, R.color.wuwa_danger),
            )
        }

        val dialog = Dialog(activity)
        dialog.setContentView(binding.root)
        dialog.window?.setBackgroundDrawable(Color.TRANSPARENT.toDrawable())
        dialog.setOnCancelListener { onCancel() }
        binding.confirmDialogCancel.setOnClickListener { dialog.cancel() }
        binding.confirmDialogConfirm.setOnClickListener {
            dialog.dismiss()
            onConfirm(binding.confirmDialogRemember.isChecked)
        }
        dialog.setOnDismissListener {
            if (activeDialog === dialog) activeDialog = null
        }
        activeDialog?.dismiss()
        activeDialog = dialog
        dialog.show()
        dialog.window?.setLayout(
            (activity.resources.displayMetrics.widthPixels * DIALOG_WIDTH_FRACTION).toInt(),
            ViewGroup.LayoutParams.WRAP_CONTENT,
        )
    }

    private companion object {
        const val DIALOG_WIDTH_FRACTION = 0.86f
    }
}
