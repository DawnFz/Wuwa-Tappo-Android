package cn.ogay.wta.core.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import cn.ogay.wta.core.model.OutfitMode
import cn.ogay.wta.core.model.PetOverlayConfig
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import java.io.IOException

private val Context.petOverlayDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "wta_pet_overlay",
)

/**
 * DataStore persistence for the overlay's enablement, drag position, size,
 * opacity and click-through mode. `enabled` also controls restoration on
 * app resume, package replacement and eligible boot broadcasts.
 */
class PetOverlayStore internal constructor(private val dataStore: DataStore<Preferences>) {
    constructor(context: Context) : this(context.applicationContext.petOverlayDataStore)

    val config: Flow<PetOverlayConfig> = dataStore.data
        .catch { error ->
            if (error is IOException) emit(emptyPreferences()) else throw error
        }
        .map(::readConfig)

    suspend fun update(transform: (PetOverlayConfig) -> PetOverlayConfig) {
        dataStore.edit { preferences ->
            writeConfig(preferences, transform(readConfig(preferences)).sanitized())
        }
    }

    suspend fun setEnabled(enabled: Boolean) = update { it.copy(enabled = enabled) }

    suspend fun setClickThrough(clickThrough: Boolean) =
        update { it.copy(clickThrough = clickThrough) }

    suspend fun setSizePercent(percent: Int) = update { it.copy(sizePercent = percent) }

    suspend fun setOpacityPercent(percent: Int) = update { it.copy(opacityPercent = percent) }

    /** The caller captures the display orientation before the asynchronous edit starts. */
    suspend fun setPosition(xFraction: Float, yFraction: Float, landscape: Boolean) = update {
        it.withPosition(xFraction, yFraction, landscape)
    }

    /** The shared reset button resets both orientation anchors in one transaction. */
    suspend fun resetPosition() = update {
        it.copy(
            xFraction = PetOverlayConfig.DEFAULT_X_FRACTION,
            yFraction = PetOverlayConfig.DEFAULT_Y_FRACTION,
            landscapeXFraction = PetOverlayConfig.DEFAULT_X_FRACTION,
            landscapeYFraction = PetOverlayConfig.DEFAULT_Y_FRACTION,
        )
    }

    private fun readConfig(preferences: Preferences): PetOverlayConfig {
        // Version 2 resets the old 112dp-position coordinates that were saved
        // before the original 248x213 pet geometry was restored; other user
        // settings (enabled, opacity, click-through, size) are preserved.
        val layoutVersion = preferences[Keys.LAYOUT_VERSION] ?: 0
        val useSavedPosition = layoutVersion >= LAYOUT_VERSION
        val saved = preferences.takeIf { useSavedPosition }
        return PetOverlayConfig(
            enabled = preferences[Keys.ENABLED] ?: false,
            restoreOnBoot = preferences[Keys.RESTORE_ON_BOOT] ?: true,
            tapEmotePercent = preferences[Keys.TAP_EMOTE_PERCENT] ?: 0,
            rotateLocally = preferences[Keys.ROTATE_LOCALLY] ?: false,
            burnInShift = preferences[Keys.BURN_IN_SHIFT] ?: true,
            alwaysShowChest = preferences[Keys.ALWAYS_SHOW_CHEST] ?: false,
            outfitMode = OutfitMode.entries.firstOrNull { it.name == preferences[Keys.OUTFIT_MODE] } ?: OutfitMode.FULL,
            clickThrough = preferences[Keys.CLICK_THROUGH] ?: false,
            sizePercent = preferences[Keys.SIZE_PERCENT] ?: PetOverlayConfig.DEFAULT_SIZE_PERCENT,
            opacityPercent = preferences[Keys.OPACITY_PERCENT] ?: PetOverlayConfig.DEFAULT_OPACITY_PERCENT,
            xFraction = saved?.get(Keys.X_FRACTION) ?: PetOverlayConfig.DEFAULT_X_FRACTION,
            yFraction = saved?.get(Keys.Y_FRACTION) ?: PetOverlayConfig.DEFAULT_Y_FRACTION,
            landscapeXFraction = saved?.get(Keys.LANDSCAPE_X) ?: PetOverlayConfig.DEFAULT_X_FRACTION,
            landscapeYFraction = saved?.get(Keys.LANDSCAPE_Y) ?: PetOverlayConfig.DEFAULT_Y_FRACTION,
        ).sanitized()
    }

    private fun writeConfig(preferences: MutablePreferences, config: PetOverlayConfig) {
        preferences[Keys.ENABLED] = config.enabled
        preferences[Keys.RESTORE_ON_BOOT] = config.restoreOnBoot
        preferences[Keys.TAP_EMOTE_PERCENT] = config.tapEmotePercent
        preferences[Keys.ROTATE_LOCALLY] = config.rotateLocally
        preferences[Keys.BURN_IN_SHIFT] = config.burnInShift
        preferences[Keys.ALWAYS_SHOW_CHEST] = config.alwaysShowChest
        preferences[Keys.OUTFIT_MODE] = config.outfitMode.name
        preferences[Keys.CLICK_THROUGH] = config.clickThrough
        preferences[Keys.SIZE_PERCENT] = config.sizePercent
        preferences[Keys.OPACITY_PERCENT] = config.opacityPercent
        preferences[Keys.X_FRACTION] = config.xFraction
        preferences[Keys.Y_FRACTION] = config.yFraction
        preferences[Keys.LANDSCAPE_X] = config.landscapeXFraction
        preferences[Keys.LANDSCAPE_Y] = config.landscapeYFraction
        preferences[Keys.LAYOUT_VERSION] = LAYOUT_VERSION
    }

    private object Keys {
        val ENABLED = booleanPreferencesKey("enabled")
        val RESTORE_ON_BOOT = booleanPreferencesKey("restore_on_boot")
        val TAP_EMOTE_PERCENT = intPreferencesKey("tap_emote_percent")
        val ROTATE_LOCALLY = booleanPreferencesKey("rotate_locally")
        val BURN_IN_SHIFT = booleanPreferencesKey("burn_in_shift")
        val ALWAYS_SHOW_CHEST = booleanPreferencesKey("always_show_chest")
        val OUTFIT_MODE = stringPreferencesKey("outfit_mode")
        val CLICK_THROUGH = booleanPreferencesKey("click_through")
        val SIZE_PERCENT = intPreferencesKey("size_percent")
        val OPACITY_PERCENT = intPreferencesKey("opacity_percent")
        val X_FRACTION = floatPreferencesKey("x_fraction")
        val Y_FRACTION = floatPreferencesKey("y_fraction")
        val LANDSCAPE_X = floatPreferencesKey("landscape_x_fraction")
        val LANDSCAPE_Y = floatPreferencesKey("landscape_y_fraction")
        val LAYOUT_VERSION = intPreferencesKey("layout_version")
    }

    private companion object {
        const val LAYOUT_VERSION = 2
    }
}
