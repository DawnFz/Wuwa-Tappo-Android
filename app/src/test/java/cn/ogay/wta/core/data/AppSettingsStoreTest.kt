package cn.ogay.wta.core.data

import androidx.datastore.core.DataStore
import androidx.datastore.core.okio.OkioStorage
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.PreferencesSerializer
import cn.ogay.wta.core.model.PresetRotationConfig
import cn.ogay.wta.core.model.PresetRotationOrder
import cn.ogay.wta.core.model.PresetRotationUnit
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

class AppSettingsStoreTest {
    @get:Rule val directory = TemporaryFolder()

    @Test
    fun hideTaskCardDefaultsFalseAndPersistsAcrossReopen() = withStore { dataStore ->
        val store = AppSettingsStore(dataStore)
        assertFalse(store.hideTaskCard.first())

        store.setHideTaskCard(true)
        assertTrue(AppSettingsStore(dataStore).hideTaskCard.first())

        store.setHideTaskCard(false)
        assertFalse(AppSettingsStore(dataStore).hideTaskCard.first())
    }

    @Test
    fun autoOpenChestDefaultsFalseAndPersistsAcrossReopen() = withStore { dataStore ->
        val store = AppSettingsStore(dataStore)
        assertFalse(store.autoOpenChest.first())

        store.setAutoOpenChest(true)
        assertTrue(AppSettingsStore(dataStore).autoOpenChest.first())

        store.setAutoOpenChest(false)
        assertFalse(AppSettingsStore(dataStore).autoOpenChest.first())
    }

    @Test
    fun updateCheckPreferencesDefaultAndPersistAcrossReopen() = withStore { dataStore ->
        val store = AppSettingsStore(dataStore)
        assertEquals(0L, store.lastUpdateCheckMs.first())
        assertEquals("", store.ignoredUpdateVersion.first())

        store.setLastUpdateCheckMs(1_700_000_000_000L)
        store.setIgnoredUpdateVersion(" 0.2.4 ")
        val reopened = AppSettingsStore(dataStore)
        assertEquals(1_700_000_000_000L, reopened.lastUpdateCheckMs.first())
        assertEquals("0.2.4", reopened.ignoredUpdateVersion.first())
    }

    @Test
    fun presetRotationDefaultsAndPersistsAcrossReopen() = withStore { dataStore ->
        val store = AppSettingsStore(dataStore)
        assertEquals(PresetRotationConfig(), store.presetRotation.first())

        store.updatePresetRotation {
            it.copy(
                enabled = true,
                unit = PresetRotationUnit.HOURS,
                minutes = 17, // snaps to 15
                hours = 6,
                order = PresetRotationOrder.RANDOM,
                nextRotateAtMs = 1_800_000_000_000L,
                lastPresetId = 42,
            )
        }
        val reopened = AppSettingsStore(dataStore).presetRotation.first()
        assertEquals(
            PresetRotationConfig(
                enabled = true,
                unit = PresetRotationUnit.HOURS,
                minutes = 15,
                hours = 6,
                order = PresetRotationOrder.RANDOM,
                nextRotateAtMs = 1_800_000_000_000L,
                lastPresetId = 42,
            ),
            reopened,
        )
    }

    private fun withStore(block: suspend (DataStore<Preferences>) -> Unit) = runTest {
        val file = directory.root.resolve("app_settings.preferences_pb")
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
