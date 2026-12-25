package cn.ogay.wta.core.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.first

private val Context.clickData by preferencesDataStore(name = "wta_clicks")
internal const val MAX_CLICK_TOTAL = 9_007_199_254_740_991L

/** Never invent a zero baseline for a missing account total, or round a frozen PC counter. */
internal fun clickBaseline(value: Long?): Long? = value?.takeIf { it in 0..MAX_CLICK_TOTAL }

/** All three numbers are cumulative. An unconfirmed send is a watermark, not an increment to replay. */
internal data class ClickTotals(val confirmed: Long, val gross: Long = confirmed, val attempted: Long = 0) {
    val pending: Long get() = gross - confirmed
    val canReport: Boolean get() = gross > maxOf(confirmed, attempted)

    /** Every accepted screen contact increments exactly once, even during an outstanding write. */
    fun touch(): ClickTotals = if (gross == MAX_CLICK_TOTAL) this else copy(gross = gross + 1)

    /** Persist the high-water mark before sending, so a crash cannot turn it into a duplicate delta. */
    fun sending(): ClickTotals = copy(attempted = gross)

    /** Only the snapshot actually sent is covered by its ACK. */
    fun acknowledge(sent: Long): ClickTotals = if (sent <= confirmed || sent > gross) this else
        ClickTotals(sent, gross, attempted.takeIf { it > sent } ?: 0)

    /** Reconcile a new server snapshot while preserving input newer than the last possible delivery. */
    fun observe(value: Long): ClickTotals {
        val server = clickBaseline(value)?.takeIf { it > confirmed } ?: return this
        if (server < attempted) return copy(confirmed = server)
        val unsent = gross - maxOf(confirmed, attempted)
        return ClickTotals(server, (server + unsent).coerceAtMost(MAX_CLICK_TOTAL))
    }
}

/** Persist counters only for outstanding work. No grant, token, event history or timing is stored. */
internal class ClickStore(private val store: DataStore<Preferences>) {
    constructor(context: Context) : this(context.applicationContext.clickData)

    /** Discard incomplete or inconsistent records rather than manufacturing an account write. */
    suspend fun load(uid: Long, server: Long): ClickTotals {
        require(uid > 0 && clickBaseline(server) != null)
        val prefs = store.data.first()
        val confirmed = clickBaseline(prefs[longPreferencesKey("confirmed_$uid")]) ?: return ClickTotals(server)
        val gross = clickBaseline(prefs[longPreferencesKey("gross_$uid")]) ?: return ClickTotals(server)
        val attempted = prefs[longPreferencesKey("attempted_$uid")] ?: return ClickTotals(server)
        if (gross < confirmed || attempted != 0L && attempted !in confirmed..gross) return ClickTotals(server)
        return ClickTotals(confirmed, gross, attempted).observe(server)
    }

    /** A single transaction covers both the outstanding total and any uncertain acknowledgement. */
    suspend fun save(uid: Long, totals: ClickTotals) {
        require(uid > 0)
        store.edit { prefs ->
            for ((field, value) in listOf(
                "confirmed" to totals.confirmed, "gross" to totals.gross, "attempted" to totals.attempted,
            )) {
                val key = longPreferencesKey("${field}_$uid")
                if (totals.pending == 0L) prefs.remove(key) else prefs[key] = value
            }
        }
    }
}
