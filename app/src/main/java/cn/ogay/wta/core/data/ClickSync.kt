package cn.ogay.wta.core.data

import cn.ogay.wta.core.model.ApiCodes
import cn.ogay.wta.core.model.UserProfile
import cn.ogay.wta.core.network.ApiError
import cn.ogay.wta.core.network.ApiErrorKind
import cn.ogay.wta.core.network.ApiResult
import cn.ogay.wta.input.TouchMode
import cn.ogay.wta.input.TouchSignal
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException

/** A generation, not a token, scopes permission callbacks and socket writes to one login. */
internal data class ClickOwner(val uid: Long, val generation: Long)

/** Reporting is intentionally the only capability exposed by a lobby connection. */
internal fun interface ClickLink {
    /** Submit exactly one snapshot and wait for its matching acknowledgement. */
    suspend fun report(gross: Long): ApiResult<Unit>
}

/** A user-facing reason to stop; never pass through process output or exception details. */
internal class ClickUnavailable(val reason: String, val retryOnResume: Boolean = false) : Exception(reason)

/** A terminal reporting failure ends network work, not the independent authorized input stream. */
internal class ClickReportingStopped(val reason: String) : Exception(reason)

/** Dashboard state is independent of profile and inventory observers, even for rapid touches. */
internal data class ClickStatus(
    val uid: Long = 0,
    val mode: TouchMode? = null,
    val phase: TouchSignal? = null,
    val totals: ClickTotals? = null,
    val online: Boolean = false,
    val reporting: Boolean = false,
    val syncPaused: Boolean = false,
    val issue: String? = null,
) {
    /** Only a live reader for the displayed account can supply physical touchscreen feedback. */
    fun countsTouchesFor(account: Long?): Boolean = uid == account && mode != null && phase == TouchSignal.Ready

    /** Local totals are never applied to an unrelated or stale profile. */
    fun gross(profile: UserProfile): Long? {
        val count = profile.totalClickCount ?: return null
        if (uid != profile.id) return count
        return totals?.observe(count)?.gross ?: count
    }

    /** The consumption field participates only in presentation, never in a report. */
    fun balance(profile: UserProfile): Long? = gross(profile)?.let { profile.balanceFor(it) }
}

/** One authorized reader at a time. All state transitions run on the caller's single dispatcher. */
internal class ClickSync(
    private val session: SessionManager,
    private val store: ClickStore,
    private val gate: WriteGate,
    private val links: (ClickOwner) -> Flow<ClickLink?>,
) {
    private val lifetime = Mutex()
    private val storeMutex = Mutex()
    private val status = MutableStateFlow(ClickStatus())
    val state = status.asStateFlow()

    // Transient visuals must never hold up accounting or replay old gestures to a newly attached pet.
    private val presses = MutableSharedFlow<ClickOwner>(
        extraBufferCapacity = 8, onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val touches = presses.asSharedFlow()

    /** Report a startup or preference failure without discarding the latest local totals. */
    fun unavailable(owner: ClickOwner, message: String) {
        if (owner != session.clickOwner()) return
        status.update { current ->
            if (current.mode != null) current
            else current.takeIf { it.uid == owner.uid }?.copy(issue = message)
                ?: ClickStatus(uid = owner.uid, issue = message)
        }
    }

    /**
     * Advance the confirmed baseline after an external gross-click submission (e.g. chest open)
     * so subsequent profile reconciliation preserves concurrent touches without double-counting.
     */
    internal suspend fun acknowledgeExternal(owner: ClickOwner, sentGross: Long) {
        if (owner != session.clickOwner()) return
        var updated: ClickTotals? = null
        status.update { current ->
            if (current.uid != owner.uid) return@update current
            val existing = current.totals ?: return@update current
            val next = existing.acknowledge(sentGross)
            updated = next
            current.copy(totals = next)
        }
        val toSave = updated ?: return
        if (owner != session.clickOwner()) return
        storeMutex.withLock {
            store.save(owner.uid, toSave)
        }
    }

    /** Disabling or losing a grant stops the timer before flushing the final local snapshot. */
    suspend fun run(owner: ClickOwner, mode: TouchMode, source: Flow<TouchSignal>) = lifetime.withLock {
        if (owner != session.clickOwner()) return@withLock
        status.value = ClickStatus(owner.uid, mode)
        val run = Run(owner)
        try {
            run.collect(source)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: ClickUnavailable) {
            status.update { it.copy(issue = failure.reason) }
        } catch (_: IOException) {
            status.update { it.copy(issue = SAVE_FAILED) }
        } finally {
            withContext(NonCancellable) {
                try {
                    run.save()
                } catch (_: IOException) {
                    status.update { it.copy(issue = SAVE_FAILED) }
                }
                status.update { current ->
                    if (owner != session.clickOwner()) ClickStatus()
                    else current.copy(mode = null, phase = null, online = false, syncPaused = false)
                }
            }
        }
    }

    /** Keep in-flight accounting and disk ordering private to this grant. */
    private inner class Run(private val owner: ClickOwner) {
        private var saved: ClickTotals? = null
        private var limited = 0
        private val totals: ClickTotals
            get() = checkNotNull(status.value.totals)

        private fun updateTotals(transform: (ClickTotals) -> ClickTotals) {
            status.update { current ->
                val existing = current.totals ?: return@update current
                current.copy(totals = transform(existing))
            }
        }

        /** Start no connection before the input service confirms that a panel is actually available. */
        suspend fun collect(source: Flow<TouchSignal>) = coroutineScope {
            val base = clickBaseline(session.profile.value?.totalClickCount) ?: throw ClickUnavailable(NO_BASELINE)
            val initial = store.load(owner.uid, base)
            status.update { it.copy(totals = initial) }
            if (owner != session.clickOwner()) return@coroutineScope
            val account = launch {
                combine(session.state, session.profile, session.loginEpoch) { _, profile, _ -> profile }
                    .collect { profile ->
                        if (owner != session.clickOwner()) {
                            this@coroutineScope.cancel()
                            return@collect
                        }
                        val count = clickBaseline(profile?.totalClickCount) ?: throw ClickUnavailable(NO_BASELINE)
                        status.update { state ->
                            val existing = state.totals ?: return@update state
                            val reconciled = existing.observe(count)
                            if (reconciled == existing) {
                                state
                            } else {
                                val settled = reconciled.pending == 0L && !state.syncPaused
                                state.copy(totals = reconciled, issue = if (settled) null else state.issue)
                            }
                        }
                    }
            }
            val storage = launch {
                // StateFlow conflates the burst while we wait. Idle and locked devices need no disk timer.
                status.map { it.totals }.distinctUntilChanged().collect { snapshot ->
                    if (saved != snapshot) {
                        delay(5_000)
                        save()
                    }
                }
            }
            val sync = launch { syncWhenReady() }
            try {
                source.collect { signal ->
                    if (owner != session.clickOwner()) throw CancellationException()
                    if (signal != TouchSignal.Down) {
                        status.update { it.copy(phase = signal) }
                        if (signal == TouchSignal.Paused) save()
                    } else if (status.value.countsTouchesFor(owner.uid)) {
                        updateTotals(ClickTotals::touch)
                        presses.tryEmit(owner)
                    }
                }
            } finally {
                listOf(account, storage, sync).forEach { it.cancel() }
            }
        }

        /** Coalesce ordinary writes; preflight, pause and teardown use this same ordered path. */
        suspend fun save() = storeMutex.withLock {
            val current = status.value.totals ?: return@withLock
            if (current == saved) return@withLock
            store.save(owner.uid, current)
            saved = current
        }

        /** Pause input and writes immediately, but keep short locks from restarting the lobby and report timer. */
        @OptIn(FlowPreview::class)
        private suspend fun syncWhenReady() {
            var started = false
            try {
                status.map { it.phase == TouchSignal.Ready }
                    .distinctUntilChanged()
                    .debounce { ready -> if (ready) 0L else REPORT_MS shl limited }
                    .distinctUntilChanged()
                    .collectLatest { ready ->
                        if (!ready) return@collectLatest
                        val resuming = started
                        started = true
                        reportWhileReady(resuming)
                    }
            } catch (stopped: ClickReportingStopped) {
                status.update { it.copy(online = false, syncPaused = true, issue = stopped.reason) }
                save()
            }
        }

        /** The next interval begins after the reply. A disconnected socket owns no timer. */
        private suspend fun reportWhileReady(resuming: Boolean) {
            var waitForFirstInterval = resuming
            try {
                links(owner).collectLatest { link ->
                    status.update { it.copy(online = link != null) }
                    if (link == null) return@collectLatest
                    // Long locks release the lobby. A new handshake is not an extra reporting tick.
                    if (waitForFirstInterval) {
                        delay(REPORT_MS)
                        waitForFirstInterval = false
                    }
                    while (currentCoroutineContext().isActive) {
                        var reported = false
                        if (status.value.phase == TouchSignal.Ready && totals.canReport) {
                            reported = gate.exclusive { send(link) }
                        }
                        if (reported && session.nextSilentSyncDelayMs() <= 0L) {
                            session.syncProfileSilently()
                        }
                        delay(REPORT_MS shl limited)
                    }
                }
            } finally {
                status.update { it.copy(online = false) }
            }
        }

        /** Hold the account gate through the ACK; never hold a disk or input lock over the network. */
        private suspend fun send(link: ClickLink): Boolean {
            if (owner != session.clickOwner() || status.value.phase != TouchSignal.Ready) return false
            val base = clickBaseline(session.profile.value?.totalClickCount) ?: throw ClickUnavailable(NO_BASELINE)
            val before = totals.observe(base)
            if (!before.canReport) return false
            var submitted = false
            var succeeded = false
            status.update { it.copy(reporting = true, totals = before.sending(), issue = null) }
            try {
                save()
                currentCoroutineContext().ensureActive()
                if (owner != session.clickOwner() || status.value.phase != TouchSignal.Ready) return false
                submitted = true
                val result = link.report(before.gross)
                if (owner != session.clickOwner()) return false
                when (result) {
                    is ApiResult.Success -> {
                        limited = 0
                        succeeded = true
                        updateTotals { it.acknowledge(before.gross) }
                        session.acknowledgeClicks(owner, before.gross)
                    }
                    is ApiResult.Failure -> failed(before, result.error)
                }
                save()
                return succeeded
            } finally {
                if (!submitted) release(before)
                status.update { it.copy(reporting = false) }
            }
        }

        /** A non-auth ACK such as 80013 says nothing about ROOT or Shizuku authorization. */
        private suspend fun failed(before: ClickTotals, error: ApiError) {
            status.update { it.copy(issue = error.displayText()) }
            if (error.isAuthFailure) {
                release(before)
                session.invalidateClickOwner(owner)
                return
            }
            if (error.kind == ApiErrorKind.LOCAL) {
                release(before)
                return
            }
            // Preserve the attempted watermark for unknown outcomes. A new contact can produce a higher
            // total, but an unlock, process restart or room change must not replay the same snapshot.
            if (error.kind != ApiErrorKind.BUSINESS || error.code != ApiCodes.RATE_LIMITED) {
                limited = 0
                return
            }
            release(before)
            if (limited >= 2) throw ClickReportingStopped(error.displayText())
            limited++
        }

        /** A definite rejection releases only this attempt, not an earlier ambiguous delivery. */
        private fun release(before: ClickTotals) {
            updateTotals { current ->
                current.copy(attempted = before.attempted.takeIf { it > current.confirmed } ?: 0)
            }
        }
    }

    private companion object {
        const val REPORT_MS = 30_000L
        const val SAVE_FAILED = "无法保存本机点击数，计数已停止"
        const val NO_BASELINE = "缺少有效的账号累计点击数，未开启同步"
    }
}
