package cn.ogay.wta.core.data

import androidx.datastore.core.DataStore
import androidx.datastore.core.okio.OkioStorage
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.PreferencesSerializer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import okio.FileSystem
import okio.Path.Companion.toOkioPath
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
