package cn.ogay.wta.feature.common

import android.app.Dialog
import android.graphics.Color
import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.StyleSpan
import android.view.ViewGroup
import androidx.appcompat.app.AppCompatActivity
import androidx.core.graphics.drawable.toDrawable
import androidx.core.view.isVisible
import cn.ogay.wta.R
import cn.ogay.wta.core.data.AppUpdateInfo
import cn.ogay.wta.core.data.AppUpdateRules
import cn.ogay.wta.databinding.DialogAppUpdateBinding

/** Paper-styled release-notes dialog rendered natively with SpannableStringBuilder (no WebView). */
class AppUpdateDialog(
    private val activity: AppCompatActivity,
) {
    private var activeDialog: Dialog? = null

    fun dismiss() {
        val current = activeDialog ?: return
        activeDialog = null
        current.setOnDismissListener(null)
        current.dismiss()
    }

    fun show(
        currentVersion: String,
        info: AppUpdateInfo,
        allowIgnore: Boolean,
        onIgnoreVersion: (String) -> Unit,
        onOpenUrl: (String) -> Unit,
    ) {
        val binding = DialogAppUpdateBinding.inflate(activity.layoutInflater)
        val dateLabel = AppUpdateRules.formatDateLabel(info.publishedAt)
        val normalizedCurrent = currentVersion.removePrefix("v").removePrefix("V")
        binding.updateDialogVersion.text = if (dateLabel.isNotEmpty()) {
            activity.getString(R.string.update_dialog_version_date, normalizedCurrent, info.version, dateLabel)
        } else {
            activity.getString(R.string.update_dialog_version, normalizedCurrent, info.version)
        }
        val lines = AppUpdateRules.parseNotes(info.notes)
        binding.updateDialogNotes.text = if (lines.isEmpty()) {
            activity.getString(R.string.update_dialog_empty_notes)
        } else {
            renderNotes(lines)
        }
        binding.updateDialogIgnore.isVisible = allowIgnore
        binding.updateDialogIgnore.isChecked = false

        val dialog = Dialog(activity)
        dialog.setContentView(binding.root)
        dialog.window?.setBackgroundDrawable(Color.TRANSPARENT.toDrawable())

        binding.updateDialogLater.setOnClickListener {
            if (allowIgnore && binding.updateDialogIgnore.isChecked) {
                onIgnoreVersion(info.version)
            }
            dialog.dismiss()
        }
        binding.updateDialogOpen.setOnClickListener {
            if (allowIgnore && binding.updateDialogIgnore.isChecked) {
                onIgnoreVersion(info.version)
            }
            dialog.dismiss()
            onOpenUrl(AppUpdateRules.sanitizeReleaseUrl(info.url))
        }
        dialog.setOnDismissListener {
            if (activeDialog === dialog) activeDialog = null
        }
        activeDialog?.setOnDismissListener(null)
        activeDialog?.dismiss()
        activeDialog = dialog
        dialog.show()
        dialog.window?.setLayout(
            (activity.resources.displayMetrics.widthPixels * DIALOG_WIDTH_FRACTION).toInt(),
            ViewGroup.LayoutParams.WRAP_CONTENT,
        )
    }

    private fun renderNotes(lines: List<AppUpdateRules.NoteLine>): CharSequence {
        val builder = SpannableStringBuilder()
        lines.forEachIndexed { index, line ->
            if (index > 0) {
                builder.append(if (line.kind == AppUpdateRules.NoteLineKind.HEADING) "\n\n" else "\n")
            }
            when (line.kind) {
                AppUpdateRules.NoteLineKind.HEADING -> {
                    val start = builder.length
                    builder.append(line.text)
                    builder.setSpan(StyleSpan(Typeface.BOLD), start, builder.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }

                AppUpdateRules.NoteLineKind.BULLET -> {
                    builder.append("• ")
                    appendWithBold(builder, line.text)
                }

                AppUpdateRules.NoteLineKind.PARAGRAPH -> {
                    appendWithBold(builder, line.text)
                }
            }
        }
        return builder
    }

    private fun appendWithBold(builder: SpannableStringBuilder, text: String) {
        var cursor = 0
        while (cursor < text.length) {
            val open = text.indexOf("**", cursor)
            if (open == -1) {
                builder.append(text, cursor, text.length)
                return
            }
            val close = text.indexOf("**", open + 2)
            if (close == -1) {
                builder.append(text, cursor, text.length)
                return
            }
            builder.append(text, cursor, open)
            val start = builder.length
            builder.append(text, open + 2, close)
            builder.setSpan(StyleSpan(Typeface.BOLD), start, builder.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            cursor = close + 2
        }
    }

    private companion object {
        const val DIALOG_WIDTH_FRACTION = 0.88f
    }
}
