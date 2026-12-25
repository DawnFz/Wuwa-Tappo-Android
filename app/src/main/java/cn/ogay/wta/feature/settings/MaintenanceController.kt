package cn.ogay.wta.feature.settings

import android.content.ContentResolver
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Button
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import cn.ogay.wta.R
import cn.ogay.wta.app.AppContainer
import cn.ogay.wta.app.MainViewModel
import cn.ogay.wta.core.network.ApiResult
import cn.ogay.wta.databinding.SettingsMaintenanceBinding
import cn.ogay.wta.feature.common.TappoConfirmDialog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

/** Local maintenance is separate from logout, inventory writes and account preferences. */
internal class MaintenanceController(
    private val activity: AppCompatActivity,
    private val binding: SettingsMaintenanceBinding,
    private val container: AppContainer,
    private val viewModel: MainViewModel,
) : DefaultLifecycleObserver {
    private val confirmation = TappoConfirmDialog(activity)
    private val createDocument = activity.registerForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain"),
    ) { uri ->
        binding.exportDiagnosticsButton.isEnabled = true
        if (uri != null) exportDiagnostics(uri)
    }

    init {
        activity.lifecycle.addObserver(this)
        binding.clearImagesButton.setOnClickListener { confirmClear() }
        binding.refreshCatalogButton.setOnClickListener { refreshCatalog() }
        binding.exportDiagnosticsButton.setOnClickListener { chooseDestination() }
    }

    /** Do not leave a dialog attached to the previous activity on rotation. */
    override fun onDestroy(owner: LifecycleOwner) {
        confirmation.dismiss()
    }

    /** Confirm the download cost without touching displayed bitmaps or local credentials. */
    private fun confirmClear() {
        confirmation.show(
            title = activity.getString(R.string.maintenance_clear_confirm),
            message = activity.getString(R.string.maintenance_clear_note),
            confirmLabel = activity.getString(R.string.maintenance_clear_images),
        ) {
            runAction(binding.clearImagesButton, R.string.maintenance_clear_failed) {
                val cleared = container.imageStore.clear()
                activity.getString(if (cleared) R.string.maintenance_clear_done else R.string.maintenance_clear_failed)
            }
        }
    }

    /** A previous cached value is not evidence that this attempt succeeded. */
    private fun refreshCatalog() {
        runAction(binding.refreshCatalogButton, R.string.maintenance_refresh_failed) {
            when (val result = container.catalogRepository.refresh()) {
                is ApiResult.Success -> activity.getString(R.string.maintenance_refresh_done)
                is ApiResult.Failure -> activity.getString(R.string.maintenance_refresh_error, result.error.displayText())
            }
        }
    }

    /** Ask for one user-selected destination, with no persistent URI or storage permission. */
    private fun chooseDestination() {
        binding.exportDiagnosticsButton.isEnabled = false
        try {
            createDocument.launch("WuwaTappoAndroid-diagnostics.txt")
        } catch (_: RuntimeException) {
            binding.exportDiagnosticsButton.isEnabled = true
            viewModel.postMessage(activity.getString(R.string.maintenance_export_unavailable))
        }
    }

    /** Report success only after the document provider has accepted and closed the stream. */
    private fun exportDiagnostics(uri: Uri) {
        runAction(binding.exportDiagnosticsButton, R.string.maintenance_export_failed) {
            withContext(Dispatchers.IO) {
                require(uri.scheme == ContentResolver.SCHEME_CONTENT)
                val report = DiagnosticsReport.render(
                    appVersion = activity.installedVersionName(),
                    androidSdk = Build.VERSION.SDK_INT,
                    overlayPermission = Settings.canDrawOverlays(activity),
                    catalog = viewModel.catalogIndex.value?.catalog,
                    collection = viewModel.collectionState.value,
                )
                val stream = activity.contentResolver.openOutputStream(uri, "wt") ?: throw IOException()
                stream.bufferedWriter(Charsets.UTF_8).use { it.write(report) }
            }
            activity.getString(R.string.maintenance_export_done)
        }
    }

    /** Disable only the selected action; provider exceptions must not expose paths in notices. */
    private fun runAction(button: Button, @StringRes failure: Int, operation: suspend () -> String) {
        if (!button.isEnabled) return
        val label = button.text
        button.isEnabled = false
        button.setText(R.string.maintenance_working)
        activity.lifecycleScope.launch {
            try {
                viewModel.postMessage(operation())
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                viewModel.postMessage(activity.getString(failure))
            } finally {
                button.text = label
                button.isEnabled = true
            }
        }
    }
}

/** Use the installed package version for both the settings label and the diagnostic summary. */
internal fun AppCompatActivity.installedVersionName(): String {
    val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        packageManager.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0))
    } else {
        @Suppress("DEPRECATION")
        packageManager.getPackageInfo(packageName, 0)
    }
    return info.versionName?.takeIf { it.isNotBlank() } ?: getString(R.string.settings_version_unknown)
}
