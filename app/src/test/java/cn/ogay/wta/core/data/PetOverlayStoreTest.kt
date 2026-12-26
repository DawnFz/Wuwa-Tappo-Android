package cn.ogay.wta.core.data

import androidx.datastore.core.DataStore
import androidx.datastore.core.okio.OkioStorage
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.PreferencesSerializer
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import cn.ogay.wta.core.model.OutfitMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import okio.FileSystem
import okio.Path.Companion.toOkioPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Check migration without needing an Android service or a device. */
class PetOverlayStoreTest {
    @get:Rule val directory = TemporaryFolder()

    /** New choices cannot reset saved v2 position, opacity or click-through during an upgrade. */
    @Test
    fun oldPreferencesKeepCoordinatesAndRoundTripNewSettings() = withStore { store ->
        val overlay = PetOverlayStore(store)
        store.edit {
            it[intPreferencesKey("layout_version")] = 2
            it[booleanPreferencesKey("enabled")] = true
            it[booleanPreferencesKey("click_through")] = true
            it[intPreferencesKey("opacity_percent")] = 76
            it[floatPreferencesKey("x_fraction")] = .25f
            it[floatPreferencesKey("y_fraction")] = .5f
            it[stringPreferencesKey("outfit_mode")] = "unexpected"
        }
        val before = overlay.config.first()
        assertTrue(before.enabled && before.clickThrough && before.restoreOnBoot && before.burnInShift)
        assertEquals(OutfitMode.FULL, before.outfitMode)
        assertFalse(before.rotateLocally)
        assertFalse(before.alwaysShowChest)
        assertEquals(0, before.tapEmotePercent)
        assertEquals(76, before.opacityPercent)
        assertEquals(.25f, before.xFraction, 0f)
        assertEquals(.5f, before.yFraction, 0f)
        assertEquals(1f, before.landscapeXFraction, 0f)
        assertEquals(1f, before.landscapeYFraction, 0f)
        val after = before.copy(
            restoreOnBoot = false,
            burnInShift = false,
            alwaysShowChest = true,
            tapEmotePercent = 31,
            outfitMode = OutfitMode.ACCESSORY,
            rotateLocally = true,
            sizePercent = 117,
        )
        overlay.update { after }
        assertEquals(after, PetOverlayStore(store).config.first())
        for ((input, expected) in listOf(80 to 80, 60 to 60, 59 to 60, 151 to 150)) {
            overlay.setSizePercent(input)
            assertEquals(after.copy(sizePercent = expected), PetOverlayStore(store).config.first())
        }
        overlay.setPosition(.9f, .1f, landscape = true)
        val wide = PetOverlayStore(store).config.first()
        assertEquals(.9f, wide.landscapeXFraction, 0f)
        assertEquals(.1f, wide.landscapeYFraction, 0f)
        assertEquals(.25f, wide.xFraction, 0f)
        assertEquals(.5f, wide.yFraction, 0f)
        overlay.setPosition(.5f, .75f, landscape = false)
        assertEquals(wide.copy(xFraction = .5f, yFraction = .75f), PetOverlayStore(store).config.first())
        overlay.resetPosition()
        assertEquals(
            wide.copy(xFraction = 1f, yFraction = 1f, landscapeXFraction = 1f, landscapeYFraction = 1f),
            PetOverlayStore(store).config.first(),
        )
    }

    /** The system cap is a rendering constraint, not a new default or a saved preference. */
    @Test
    fun togglingPassThroughPreservesOpacityAcrossReopen() = withStore { store ->
        val overlay = PetOverlayStore(store)
        assertEquals(100, overlay.config.first().opacityPercent)
        for (percent in listOf(100, 70, 80, 90)) {
            overlay.setOpacityPercent(percent)
            for (through in listOf(true, false)) {
                overlay.setClickThrough(through)
                val restored = PetOverlayStore(store).config.first()
                assertEquals(through, restored.clickThrough)
                assertEquals(percent, restored.opacityPercent)
                val expected = if (through) minOf(percent, 80) else percent
                assertEquals(expected / 100f, restored.selfWindowOpacity(.8f), 0f)
            }
        }
    }

    /** Exercise the real preference serializer and close its writer before the test directory is removed. */
    private fun withStore(block: suspend (DataStore<Preferences>) -> Unit) = runTest {
        val file = directory.root.resolve("pet.preferences_pb")
        val job = Job()
        val store = PreferenceDataStoreFactory.create(
            storage = OkioStorage(FileSystem.SYSTEM, PreferencesSerializer) { file.toOkioPath() },
            scope = CoroutineScope(Dispatchers.IO + job),
        )
        try {
            block(store)
        } finally {
            job.cancelAndJoin()
        }
    }
}
