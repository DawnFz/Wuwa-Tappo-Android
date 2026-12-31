package cn.ogay.wta.feature.settings

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Intent
import android.os.Build
import android.os.PersistableBundle
import android.provider.Settings
import android.widget.CompoundButton
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.net.toUri
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import cn.ogay.wta.R
import cn.ogay.wta.app.AppContainer
import cn.ogay.wta.app.MainViewModel
import cn.ogay.wta.app.applyExcludeFromRecents
import cn.ogay.wta.core.data.CollectionState
import cn.ogay.wta.core.data.PresetRotationRules
import cn.ogay.wta.core.data.UpdateCheckResult
import cn.ogay.wta.core.model.OutfitMode
import cn.ogay.wta.core.model.PetOverlayConfig
import cn.ogay.wta.core.model.PresetRotationConfig
import cn.ogay.wta.core.model.PresetRotationOrder
import cn.ogay.wta.core.model.PresetRotationUnit
import cn.ogay.wta.core.model.UserProfile
import cn.ogay.wta.databinding.PageSettingsBinding
import cn.ogay.wta.feature.common.AppUpdateDialog
import cn.ogay.wta.feature.common.TappoConfirmDialog
import cn.ogay.wta.feature.common.observeVisiblePage
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import java.io.IOException
import kotlin.math.roundToInt

/**
 * Settings page: account/session, overlay permission and desktop-pet controls.
 * App-scoped window owners keep the UI independent of the current Activity.
 */
class SettingsPageController(
    private val activity: AppCompatActivity,
    private val binding: PageSettingsBinding,
    private val viewModel: MainViewModel,
    container: AppContainer,
    visible: Flow<Boolean>,
) {
    private val appSettingsStore = container.appSettingsStore
    private val appUpdateChecker = container.appUpdateChecker
    private val overlayStore = container.petOverlayStore
    private val windows = container.petWindows
    private val sessionManager = container.sessionManager
    private val tokenDialog = TappoConfirmDialog(activity)
    private val autoChestDialog = TappoConfirmDialog(activity)
    private val updateDialog = AppUpdateDialog(activity)
    private var persistedHideTaskCard = false
    private var persistedAutoOpenChest = false
    private var persistedPresetRotation = PresetRotationConfig()
    private var activePresetUnit = PresetRotationUnit.MINUTES
    private var trackingPresetSlider = false
    private var outfitMode = OutfitMode.FULL
    private val size = PercentControl(
        binding.settingsPetSizeSlider, binding.settingsPetSizeLabel,
        PetOverlayConfig.MIN_SIZE_PERCENT..PetOverlayConfig.MAX_SIZE_PERCENT,
        { activity.getString(R.string.settings_overlay_size, it) }, overlayStore::setSizePercent,
    )
    private val opacity = PercentControl(
        binding.settingsPetOpacitySlider, binding.settingsPetOpacityLabel,
        PetOverlayConfig.MIN_OPACITY_PERCENT..PetOverlayConfig.MAX_OPACITY_PERCENT,
        ::opacityLabel, overlayStore::setOpacityPercent,
    )
    private val tap = PercentControl(
        binding.settingsPetTapSlider, binding.settingsPetTapLabel, 0..100,
        { activity.getString(R.string.settings_pet_tap_emote, it) },
    ) { percent -> overlayStore.update { it.copy(tapEmotePercent = percent) } }
    private var persisted = PetOverlayConfig()
    private var pendingEnable = false
    private val overlays = container.overlays
    private val touch = TouchSettings(activity, binding, container, visible, viewModel::postMessage)

    init {
        binding.settingsLogoutButton.setOnClickListener { viewModel.logout() }
        binding.settingsCopyTokenButton.setOnClickListener { confirmCopyToken() }
        binding.settingsOverlayButton.setOnClickListener { openOverlaySettings() }
        binding.settingsGeneral.settingsHideTaskCardSwitch.setOnClickListener {
            changeHideTaskCard(binding.settingsGeneral.settingsHideTaskCardSwitch.isChecked)
        }
        binding.settingsGeneral.settingsAutoOpenChestSwitch.setOnClickListener {
            changeAutoOpenChest(binding.settingsGeneral.settingsAutoOpenChestSwitch.isChecked)
        }
        binding.settingsVersionText.text = activity.getString(
            R.string.settings_version,
            activity.installedVersionName(),
        )
        binding.settingsCheckUpdateButton.setOnClickListener { checkForUpdatesManual() }
        MaintenanceController(activity, binding.settingsMaintenance, container, viewModel)
        bindPetControls()
        bindPresetRotationControls()
        observe(visible)
    }

    fun onResume() {
        touch.restore()
        if (binding.root.isVisible) refreshOverlayStatus()
        if (pendingEnable) {
            pendingEnable = false
            if (Settings.canDrawOverlays(activity)) {
                startOverlay()
            } else {
                viewModel.postMessage(activity.getString(R.string.settings_overlay_permission_needed))
            }
        }
    }

    private fun refreshOverlayStatus() {
        binding.settingsOverlayStatus.setText(
            if (Settings.canDrawOverlays(activity)) {
                R.string.settings_overlay_status_granted
            } else {
                R.string.settings_overlay_status_missing
            },
        )
    }

    private fun bindPetControls() {
        binding.settingsPetEnabledSwitch.setOnClickListener { changeEnabled(binding.settingsPetEnabledSwitch.isChecked) }
        bindSwitch(binding.settingsPetClickThroughSwitch) { copy(clickThrough = it) }
        bindSwitch(binding.settingsPetBurnInSwitch) { copy(burnInShift = it) }
        bindSwitch(binding.settingsPetAlwaysShowChestSwitch) { copy(alwaysShowChest = it) }
        bindSwitch(binding.settingsPetBootSwitch) { copy(restoreOnBoot = it) }
        binding.settingsPetRotateSwitch.setOnClickListener {
            val checked = binding.settingsPetRotateSwitch.isChecked
            saveConfig {
                overlayStore.update { it.copy(rotateLocally = checked) }
                if (checked && persistedPresetRotation.enabled) {
                    appSettingsStore.updatePresetRotation { it.copy(enabled = false, nextRotateAtMs = 0L) }
                }
            }
        }
        binding.settingsPetVisibilityButton.setOnClickListener { windows.setHidden(!windows.hidden.value) }
        binding.settingsPetOutfitMode.setItems(
            listOf(R.string.settings_pet_outfit_full, R.string.settings_pet_outfit_character, R.string.settings_pet_outfit_part)
                .map { activity.getString(it) },
        ) { position ->
            val mode = OutfitMode.entries[position]
            outfitMode = mode
            saveConfig { overlayStore.update { it.copy(outfitMode = mode) } }
        }
        binding.settingsPetResetPositionButton.setOnClickListener {
            saveConfig { overlayStore.resetPosition() }
        }
        // Do not submit a default mode while the first stored selection is still loading.
        binding.settingsPetRandomOutfitButton.isEnabled = false
        binding.settingsPetRandomOutfitButton.setOnClickListener {
            viewModel.randomizeOutfit(outfitMode)
        }
    }

    private fun bindPresetRotationControls() {
        val card = binding.settingsPresetRotation
        card.settingsPresetRotationSwitch.setOnClickListener {
            val checked = card.settingsPresetRotationSwitch.isChecked
            savePresetRotation { current ->
                if (checked) {
                    val next = current.copy(enabled = true)
                    next.copy(nextRotateAtMs = System.currentTimeMillis() + next.intervalMs)
                } else {
                    current.copy(enabled = false, nextRotateAtMs = 0L)
                }
            }
            if (checked && persisted.rotateLocally) {
                saveConfig { overlayStore.update { it.copy(rotateLocally = false) } }
            }
        }
        card.settingsPresetRotationOrder.setItems(
            listOf(
                activity.getString(R.string.settings_preset_rotation_order_sequential),
                activity.getString(R.string.settings_preset_rotation_order_random),
            ),
        ) { position ->
            val order = PresetRotationOrder.entries[position]
            if (order == persistedPresetRotation.order) return@setItems
            savePresetRotation { it.copy(order = order) }
        }
        card.settingsPresetRotationUnit.setItems(
            listOf(
                activity.getString(R.string.settings_preset_rotation_unit_minutes),
                activity.getString(R.string.settings_preset_rotation_unit_hours),
            ),
        ) { position ->
            val unit = PresetRotationUnit.entries[position]
            if (unit == activePresetUnit) return@setItems
            activePresetUnit = unit
            val preview = persistedPresetRotation.copy(unit = unit)
            renderPresetSlider(preview, force = true)
            savePresetRotation { current ->
                val next = current.copy(unit = unit)
                if (next.enabled) next.copy(nextRotateAtMs = System.currentTimeMillis() + next.intervalMs) else next
            }
        }
        card.settingsPresetRotationSlider.keyProgressIncrement = 1
        card.settingsPresetRotationSlider.setOnSeekBarChangeListener(
            object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    val unit = activePresetUnit
                    val value = when (unit) {
                        PresetRotationUnit.MINUTES -> PresetRotationConfig.minutesForStep(progress)
                        PresetRotationUnit.HOURS -> PresetRotationConfig.hoursForStep(progress)
                    }
                    card.settingsPresetRotationIntervalLabel.text = formatPresetInterval(unit, value)
                    if (!trackingPresetSlider) commitPresetInterval(unit, value)
                }

                override fun onStartTrackingTouch(bar: SeekBar) {
                    trackingPresetSlider = true
                }

                override fun onStopTrackingTouch(bar: SeekBar) {
                    trackingPresetSlider = false
                    val unit = activePresetUnit
                    val value = when (unit) {
                        PresetRotationUnit.MINUTES -> PresetRotationConfig.minutesForStep(bar.progress)
                        PresetRotationUnit.HOURS -> PresetRotationConfig.hoursForStep(bar.progress)
                    }
                    commitPresetInterval(unit, value)
                }
            },
        )
        renderPresetRotation(persistedPresetRotation)
    }

    private fun commitPresetInterval(unit: PresetRotationUnit, value: Int) {
        savePresetRotation { current ->
            val next = when (unit) {
                PresetRotationUnit.MINUTES -> current.copy(unit = unit, minutes = value)
                PresetRotationUnit.HOURS -> current.copy(unit = unit, hours = value)
            }
            if (next.enabled) next.copy(nextRotateAtMs = System.currentTimeMillis() + next.intervalMs) else next
        }
    }

    private fun savePresetRotation(transform: (PresetRotationConfig) -> PresetRotationConfig) {
        activity.lifecycleScope.launch {
            try {
                appSettingsStore.updatePresetRotation(transform)
            } catch (_: IOException) {
                renderPresetRotation(persistedPresetRotation)
                viewModel.postMessage(activity.getString(R.string.settings_app_save_failed))
            }
        }
    }

    private fun renderPresetRotation(config: PresetRotationConfig) {
        persistedPresetRotation = config
        activePresetUnit = config.unit
        val card = binding.settingsPresetRotation
        card.settingsPresetRotationSwitch.isChecked = config.enabled
        card.settingsPresetRotationOrder.select(config.order.ordinal)
        card.settingsPresetRotationUnit.select(config.unit.ordinal)
        renderPresetSlider(config, force = false)
    }

    private fun renderPresetSlider(config: PresetRotationConfig, force: Boolean) {
        if (trackingPresetSlider && !force) return
        val card = binding.settingsPresetRotation
        val slider = card.settingsPresetRotationSlider
        val maxStep = when (config.unit) {
            PresetRotationUnit.MINUTES -> PresetRotationConfig.MINUTE_SLIDER_MAX
            PresetRotationUnit.HOURS -> PresetRotationConfig.HOUR_SLIDER_MAX
        }
        val step = when (config.unit) {
            PresetRotationUnit.MINUTES -> PresetRotationConfig.stepForMinutes(config.minutes)
            PresetRotationUnit.HOURS -> PresetRotationConfig.stepForHours(config.hours)
        }
        if (slider.max != maxStep) slider.max = maxStep
        slider.progress = step
        card.settingsPresetRotationIntervalLabel.text = formatPresetInterval(config.unit, config.activeValue)
    }

    private fun formatPresetInterval(unit: PresetRotationUnit, value: Int): String = when (unit) {
        PresetRotationUnit.MINUTES -> activity.getString(R.string.settings_preset_rotation_interval_minutes, value)
        PresetRotationUnit.HOURS -> activity.getString(R.string.settings_preset_rotation_interval_hours, value)
    }

    private fun renderPresetHint(state: CollectionState, profile: UserProfile?) {
        val scoped = state.forProfile(profile)
        val count = PresetRotationRules.validPresets(scoped.presets).size
        binding.settingsPresetRotation.settingsPresetRotationHint.text = if (
            scoped.presetsLoaded && count < PresetRotationRules.MIN_PRESETS
        ) {
            activity.getString(R.string.settings_preset_rotation_need_more, count)
        } else {
            activity.getString(R.string.settings_preset_rotation_note)
        }
    }

    /** Updating the switch from a stored value must not persist another write. */
    private fun bindSwitch(button: CompoundButton, update: PetOverlayConfig.(Boolean) -> PetOverlayConfig) {
        button.setOnClickListener {
            val checked = button.isChecked
            saveConfig { overlayStore.update { it.update(checked) } }
        }
    }

    /** Keep the last committed controls on disk failures, without exposing storage paths. */
    private fun saveConfig(block: suspend () -> Unit) {
        activity.lifecycleScope.launch {
            try {
                block()
            } catch (_: IOException) {
                renderConfig(persisted)
                viewModel.postMessage(activity.getString(R.string.settings_pet_save_failed))
            }
        }
    }

    private fun changeEnabled(enabled: Boolean) {
        if (!enabled) {
            pendingEnable = false
            saveConfig {
                overlayStore.setEnabled(false)
                overlays.stopSelf()
            }
            return
        }
        if (!Settings.canDrawOverlays(activity)) {
            pendingEnable = true
            binding.settingsPetEnabledSwitch.isChecked = false
            openOverlaySettings()
            return
        }
        startOverlay()
    }

    private fun changeHideTaskCard(enabled: Boolean) {
        activity.applyExcludeFromRecents(enabled)
        activity.lifecycleScope.launch {
            try {
                appSettingsStore.setHideTaskCard(enabled)
            } catch (_: IOException) {
                binding.settingsGeneral.settingsHideTaskCardSwitch.isChecked = persistedHideTaskCard
                activity.applyExcludeFromRecents(persistedHideTaskCard)
                viewModel.postMessage(activity.getString(R.string.settings_app_save_failed))
            }
        }
    }

    private fun changeAutoOpenChest(enabled: Boolean) {
        if (!enabled) {
            persistAutoOpenChest(false)
            return
        }
        binding.settingsGeneral.settingsAutoOpenChestSwitch.isChecked = false
        autoChestDialog.show(
            title = activity.getString(R.string.settings_auto_open_chest_confirm_title),
            message = activity.getString(R.string.settings_auto_open_chest_confirm_message),
            confirmLabel = activity.getString(R.string.settings_auto_open_chest_confirm_action),
            danger = false,
        ) {
            if (binding.root.isVisible) {
                binding.settingsGeneral.settingsAutoOpenChestSwitch.isChecked = true
                persistAutoOpenChest(true)
            }
        }
    }

    private fun persistAutoOpenChest(enabled: Boolean) {
        activity.lifecycleScope.launch {
            try {
                appSettingsStore.setAutoOpenChest(enabled)
            } catch (_: IOException) {
                binding.settingsGeneral.settingsAutoOpenChestSwitch.isChecked = persistedAutoOpenChest
                viewModel.postMessage(activity.getString(R.string.settings_app_save_failed))
            }
        }
    }

    private fun startOverlay() {
        saveConfig {
            overlayStore.setEnabled(true)
            if (!overlays.showSelf()) {
                overlayStore.setEnabled(false)
                viewModel.postMessage(activity.getString(R.string.settings_overlay_start_failed))
            }
        }
    }

    /** Register result launchers at creation, but collect display state only while selected. */
    private fun observe(visible: Flow<Boolean>) {
        activity.observeVisiblePage(visible) {
            refreshOverlayStatus()
            try {
                coroutineScope {
                    launch {
                        viewModel.profile.collect { profile ->
                            renderProfile(profile)
                            renderPresetHint(viewModel.collectionState.value, profile)
                        }
                    }
                    launch {
                        viewModel.collectionState.collect { state ->
                            renderPresetHint(state, viewModel.profile.value)
                        }
                    }
                    launch {
                        overlayStore.config.collect(::renderConfig)
                    }
                    launch {
                        appSettingsStore.presetRotation.collect(::renderPresetRotation)
                    }
                    launch {
                        appSettingsStore.hideTaskCard.collect { hidden ->
                            persistedHideTaskCard = hidden
                            binding.settingsGeneral.settingsHideTaskCardSwitch.isChecked = hidden
                        }
                    }
                    launch {
                        appSettingsStore.autoOpenChest.collect { enabled ->
                            persistedAutoOpenChest = enabled
                            binding.settingsGeneral.settingsAutoOpenChestSwitch.isChecked = enabled
                        }
                    }
                    launch {
                        windows.hidden.collect { hidden ->
                            binding.settingsPetVisibilityButton.setText(if (hidden) R.string.pet_show_all else R.string.pet_hide_all)
                        }
                    }
                }
            } finally {
                tokenDialog.dismiss()
                autoChestDialog.dismiss()
                updateDialog.dismiss()
            }
        }
    }

    private fun confirmCopyToken() {
        if (sessionManager.currentToken() == null) {
            viewModel.postMessage(activity.getString(R.string.settings_copy_token_unavailable))
            return
        }
        tokenDialog.show(
            title = activity.getString(R.string.settings_copy_token_confirm_title),
            message = activity.getString(R.string.settings_copy_token_confirm_message),
            confirmLabel = activity.getString(R.string.settings_copy_token_confirm_action),
            danger = true,
        ) {
            if (binding.root.isVisible) copyCurrentToken()
        }
    }

    private fun copyCurrentToken() {
        val token = sessionManager.currentToken()
        if (token == null) {
            viewModel.postMessage(activity.getString(R.string.settings_copy_token_unavailable))
            return
        }
        val clipboard = activity.getSystemService(ClipboardManager::class.java)
        val copied = try {
            if (clipboard == null) {
                false
            } else {
                val clip = ClipData.newPlainText(activity.getString(R.string.settings_copy_token_label), token)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    clip.description.extras = PersistableBundle().apply {
                        putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
                    }
                }
                clipboard.setPrimaryClip(clip)
                true
            }
        } catch (_: RuntimeException) {
            false
        }
        viewModel.postMessage(
            activity.getString(if (copied) R.string.settings_copy_token_done else R.string.settings_copy_token_failed),
        )
    }

    private fun renderProfile(profile: UserProfile?) {
        if (profile == null) {
            binding.settingsAccountName.setText(R.string.settings_account_loading)
            binding.settingsPlayerId.text = ""
            return
        }
        binding.settingsAccountName.text = profile.displayName
        binding.settingsPlayerId.text = if (profile.playerId.isNotBlank()) {
            activity.getString(R.string.settings_player_id, profile.playerId)
        } else {
            ""
        }
    }

    /** Preview only the limited self window; the thumb and member pets retain the requested value. */
    private fun opacityLabel(percent: Int): String {
        val effective = (overlays.selfOpacity(persisted.copy(opacityPercent = percent)) * 100).roundToInt()
        return if (effective < percent) {
            activity.getString(R.string.settings_overlay_opacity_limited, percent, effective)
        } else {
            activity.getString(R.string.settings_overlay_opacity, percent)
        }
    }

    private fun renderConfig(config: PetOverlayConfig) {
        persisted = config
        binding.settingsPetEnabledSwitch.isChecked = config.enabled
        binding.settingsPetClickThroughSwitch.isChecked = config.clickThrough
        binding.settingsPetBurnInSwitch.isChecked = config.burnInShift
        binding.settingsPetAlwaysShowChestSwitch.isChecked = config.alwaysShowChest
        binding.settingsPetBootSwitch.isChecked = config.restoreOnBoot
        binding.settingsPetRotateSwitch.isChecked = config.rotateLocally
        outfitMode = config.outfitMode
        binding.settingsPetOutfitMode.select(outfitMode.ordinal)
        binding.settingsPetRandomOutfitButton.isEnabled = true
        size.render(config.sizePercent)
        opacity.render(config.opacityPercent)
        tap.render(config.tapEmotePercent)
        binding.settingsPetClickThroughSwitch.isEnabled = config.enabled
    }

    private fun checkForUpdatesManual() {
        val button = binding.settingsCheckUpdateButton
        if (!button.isEnabled) return
        button.isEnabled = false
        button.setText(R.string.update_checking)
        val currentVersion = activity.installedVersionName()
        activity.lifecycleScope.launch {
            try {
                when (val result = appUpdateChecker.checkManual(currentVersion)) {
                    is UpdateCheckResult.Available -> {
                        if (binding.root.isVisible) {
                            updateDialog.show(
                                currentVersion = currentVersion,
                                info = result.info,
                                allowIgnore = false,
                                onIgnoreVersion = { },
                                onOpenUrl = ::openExternalUrl,
                            )
                        }
                    }

                    is UpdateCheckResult.UpToDate -> {
                        viewModel.postMessage(activity.getString(R.string.update_up_to_date, result.latestVersion))
                    }

                    is UpdateCheckResult.Failed -> {
                        viewModel.postMessage(activity.getString(R.string.update_check_failed, result.error.displayText()))
                    }
                }
            } finally {
                button.isEnabled = true
                button.setText(R.string.update_check_button)
            }
        }
    }

    private fun openExternalUrl(url: String) {
        try {
            activity.startActivity(Intent(Intent.ACTION_VIEW, url.toUri()))
        } catch (_: ActivityNotFoundException) {
            viewModel.postMessage(activity.getString(R.string.update_browser_unavailable))
        }
    }

    private fun openOverlaySettings() {
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            "package:${activity.packageName}".toUri(),
        )
        try {
            activity.startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            viewModel.postMessage(activity.getString(R.string.settings_overlay_unavailable))
        }
    }

    /** Show one-percent steps live, but write a single DataStore edit per completed drag. */
    private inner class PercentControl(
        private val slider: SeekBar,
        private val label: TextView,
        range: IntRange,
        private val format: (Int) -> String,
        private val save: suspend (Int) -> Unit,
    ) : SeekBar.OnSeekBarChangeListener {
        private var tracking = false

        init {
            slider.max = range.last
            slider.min = range.first
            slider.keyProgressIncrement = 1
            slider.setOnSeekBarChangeListener(this)
        }

        /** A simultaneous setting update must not drag the thumb away from the finger. */
        fun render(percent: Int) {
            if (tracking) return
            slider.progress = percent
            label.text = format(percent)
        }

        override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
            if (!fromUser) return
            label.text = format(progress)
            if (!tracking) commit(progress)
        }

        override fun onStartTrackingTouch(bar: SeekBar) {
            tracking = true
        }

        override fun onStopTrackingTouch(bar: SeekBar) {
            tracking = false
            commit(bar.progress)
        }

        /** Keyboard and accessibility updates do not have a stop-tracking callback. */
        private fun commit(percent: Int) {
            saveConfig { save(percent) }
        }
    }
}
