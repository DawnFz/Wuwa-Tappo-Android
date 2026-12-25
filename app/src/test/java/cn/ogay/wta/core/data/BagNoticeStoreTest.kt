package cn.ogay.wta.core.data

import androidx.datastore.core.DataStore
import androidx.datastore.core.okio.OkioStorage
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.PreferencesSerializer
import androidx.datastore.preferences.core.emptyPreferences
import cn.ogay.wta.core.model.BagAsset
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.runTest
import okio.FileSystem
import okio.Path.Companion.toOkioPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

/** Exercise the same atomic Preferences edits as production without an Android Context. */
class BagNoticeStoreTest {
    @get:Rule val directory = TemporaryFolder()
    private val disk = MemoryPreferences()
    private val store = BagNoticeStore(disk)

    /** Reopen the actual preferences file; no in-memory instance should be needed for recovery. */
    @Test
    fun markersAndSwitchChoiceSurviveReopeningDataStore() = runTest {
        val file = directory.root.resolve("bag.preferences_pb")
        repeat(2) { pass ->
            val job = Job()
            try {
                // The Android file backend uses File.renameTo, which cannot replace a file on Windows.
                // Keep the same Preferences wire format and use DataStore's portable filesystem backend.
                val preferences = PreferenceDataStoreFactory.create(
                    storage = OkioStorage(FileSystem.SYSTEM, PreferencesSerializer) { file.toOkioPath() },
                    scope = CoroutineScope(Dispatchers.IO + job),
                )
                val instance = BagNoticeStore(preferences)
                if (pass == 0) {
                    assertTrue(instance.sync(7, items(1)).isEmpty())
                    assertTrue(preferences.data.first().asMap().isNotEmpty())
                    assertEquals(setOf(2, 3), instance.sync(7, items(1, 2, 3)))
                    assertEquals(setOf(2), instance.markRead(7, 3))
                    instance.rememberSwitchChoice(7)
                    assertTrue(instance.skipSwitchConfirmation(7))
                    assertTrue(file.length() > 0)
                } else {
                    assertEquals(setOf(2), instance.sync(7, items(1, 2, 3)))
                    assertTrue(instance.skipSwitchConfirmation(7))
                    assertFalse(instance.skipSwitchConfirmation(8))
                }
            } finally {
                job.cancelAndJoin()
            }
        }
    }

    /** Initial empty and populated snapshots are both valid per-account baselines. */
    @Test
    fun firstSyncIsQuietAndAnotherAccountHasItsOwnHistory() = runTest {
        assertTrue(store.sync(1, items(2, 3)).isEmpty())
        assertTrue(store.sync(2, emptyList()).isEmpty())
        assertEquals(setOf(5), store.sync(1, items(2, 3, 5)))
        assertEquals(setOf(2, 3), store.sync(2, items(2, 3)))
        assertTrue(store.sync(0, items(1, 2)).isEmpty())
        assertEquals(setOf(5), BagNoticeStore(disk).sync(1, items(3, 5)))
        store.rememberSwitchChoice(1)
        assertTrue(BagNoticeStore(disk).skipSwitchConfirmation(1))
        assertFalse(store.skipSwitchConfirmation(2))
    }

    /** Remember distinct discoveries, not duplicates, quantity changes or reacquired old items. */
    @Test
    fun newIdsSurviveRefreshUntilReadOrNoLongerOwned() = runTest {
        store.sync(1, items(1))
        assertEquals(setOf(2, 3, 4), store.sync(1, items(0, 2, 3, 4, 4) + BagAsset(5, quantity = 0)))
        assertEquals(setOf(2, 3), store.sync(1, items(1, 2, 3) + BagAsset(1, quantity = 9)))
        assertEquals(setOf(3), store.markRead(1, 2))
        assertEquals(setOf(3), store.sync(1, items(1, 2, 3, 4)))
        assertTrue(store.markRead(1, null).isEmpty())
        assertTrue(BagNoticeStore(disk).sync(1, items(1, 2, 3)).isEmpty())
    }

    /** A refresh cannot reintroduce a dismissed marker. */
    @Test
    fun independentEditsDoNotLoseOneAnother() = runTest {
        store.sync(1, items(1))
        store.sync(1, items(1, 2, 3))
        coroutineScope {
            launch { store.markRead(1, 2) }
            launch { store.markRead(1, 3) }
            launch { store.sync(1, items(1, 2, 3, 4)) }
        }
        assertEquals(setOf(4), store.sync(1, items(1, 2, 3, 4)))
    }

    /** An unavailable preferences file cannot turn a successful inventory read into an error. */
    @Test
    fun ioFailureLeavesRemoteOperationsUsable() = runTest {
        disk.failWrites = true
        assertTrue(store.sync(1, items(2)).isEmpty())
        assertTrue(store.markRead(1, null).isEmpty())
        store.rememberSwitchChoice(1)
        assertFalse(store.skipSwitchConfirmation(1))
    }

    /** Synthesize a positive-quantity server snapshot. */
    private fun items(vararg ids: Int) = ids.map { BagAsset(it, quantity = 1) }

    /** Retain Preferences across store recreation and serialize edits like DataStore. */
    private class MemoryPreferences : DataStore<Preferences> {
        override val data = MutableStateFlow(emptyPreferences())
        private val mutex = Mutex()
        var failWrites = false

        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences = mutex.withLock {
            if (failWrites) throw IOException("disk full")
            transform(data.value).also { data.value = it }
        }
    }
}
