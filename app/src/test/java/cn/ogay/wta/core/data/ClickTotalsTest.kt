package cn.ogay.wta.core.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import cn.ogay.wta.core.model.UserProfile
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Absolute reports use a separate high-water mark; no consumption or raw input is persisted. */
class ClickTotalsTest {
    /** Sending 103 does not include the next two pulses, even if those arrive before the ACK. */
    @Test
    fun acknowledgementOnlySettlesTheCapturedTotal() {
        var current = ClickTotals(100)
        assertFalse(current.canReport)
        repeat(3) { current = current.touch() }
        assertEquals(103L, current.gross)
        assertEquals(3L, current.pending)
        val sent = current.gross
        current = current.sending().touch().touch().acknowledge(sent)
        assertEquals(ClickTotals(103, 105), current)
        assertTrue(current.canReport)
        assertEquals(current, current.acknowledge(sent))
        assertEquals(current, current.observe(100))
        assertEquals(ClickTotals(105), current.acknowledge(105))
    }

    /** A fresh profile can confirm an ambiguous report but must not erase subsequent offline input. */
    @Test
    fun higherServerTotalReconcilesOnlyThePreviouslySentPrefix() {
        val sent = ClickTotals(100, 110).sending()
        assertFalse(sent.canReport)
        assertTrue(sent.touch().canReport)
        assertEquals(ClickTotals(115, 116), sent.touch().observe(115))
        assertEquals(ClickTotals(115, 125), ClickTotals(100, 110).observe(115))
        assertEquals(ClickTotals(103, 110, 110), sent.observe(103))
    }

    /** Avoid both signed overflow and reports that lose precision in the PC number model. */
    @Test
    fun freezeAtTheSafeIntegerBoundaryAndRejectMissingBaselines() {
        val last = ClickTotals(MAX_CLICK_TOTAL - 1).touch()
        assertEquals(MAX_CLICK_TOTAL, last.gross)
        assertEquals(last, last.touch())
        assertEquals(last, last.observe(-1))
        assertNull(clickBaseline(null))
        assertNull(clickBaseline(-1))
        assertNull(clickBaseline(Long.MAX_VALUE))
        assertEquals(0L, clickBaseline(0))
    }

    /** Pending work changes both displays, but only for the owner and without mutating the profile. */
    @Test
    fun displayAndBalanceUseOnlyMatchingPendingClicks() {
        val profile = UserProfile(id = 10, totalClickCount = 100, totalClickConsume = 45)
        val status = ClickStatus(uid = 10, totals = ClickTotals(100, 107))
        assertEquals(107L, status.gross(profile))
        assertEquals(62L, status.balance(profile))
        assertEquals(55L, status.balance(profile.copy(id = 11)))
        assertEquals(0L, status.balance(profile.copy(totalClickConsume = 150)))
        assertEquals(55L, profile.availableClicks)
        assertNull(status.gross(profile.copy(totalClickCount = null)))
    }

    /** A process kill after sending must not transform an uncertain total into another increment. */
    @Test
    fun storageSurvivesRestartAndIsIsolatedByAccount() = runTest {
        val disk = object : DataStore<Preferences> {
            override val data = MutableStateFlow(emptyPreferences())
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences) =
                transform(data.value).also { data.value = it }
        }
        val total = ClickTotals(25, 31).sending().touch()
        ClickStore(disk).save(5, total)
        val reopened = ClickStore(disk)
        assertEquals(ClickTotals(30), reopened.load(6, 30))
        assertEquals(total, reopened.load(5, 25))
        assertEquals(ClickTotals(31, 32), reopened.load(5, 31))
        reopened.save(5, total.acknowledge(32))
        assertTrue(disk.data.value.asMap().isEmpty())
    }
}
