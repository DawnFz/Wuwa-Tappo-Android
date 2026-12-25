package cn.ogay.wta.input

import cn.ogay.wta.core.data.ClickOwner
import cn.ogay.wta.core.data.ClickSync
import cn.ogay.wta.core.data.ClickUnavailable
import cn.ogay.wta.core.data.SessionManager
import cn.ogay.wta.core.data.clickBaseline
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.dropWhile
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

/**
 * Process-scoped reader owner matching PetOverlays. Survives MainActivity
 * destruction (e.g. when excluded from Recents), while releasing on logout,
 * session invalidation, manual stop, or process exit.
 */
internal class TouchCounting(
    private val session: SessionManager,
    private val clicks: ClickSync,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    private val unlocked: Flow<Boolean>? = null,
    private val signals: (mode: TouchMode, interactive: Boolean) -> Flow<TouchSignal>,
) {
    private val selection = MutableStateFlow<TouchMode?>(null)
    val remembered = selection.asStateFlow()
    private var checked: ClickOwner? = null
    private var operation: Job? = null
    private var unlockRetry: Job? = null

    /** Resume once, from the signed-in UI only. A permission dialog or rotation must not start a second bind. */
    fun restore() {
        val owner = session.clickOwner() ?: return
        if (owner == checked) return
        start(owner, requested = null)
    }

    /** Only an explicit, still-current confirmation may initiate a permission request. */
    fun enable(owner: ClickOwner, mode: TouchMode) {
        if (owner != session.clickOwner() || clicks.state.value.mode != null) return
        if (clickBaseline(session.profile.value?.totalClickCount) != null) start(owner, mode)
    }

    /** Stop immediately, then serialize removal of the preference behind any in-flight Ready write. */
    fun stop() {
        val owner = session.clickOwner() ?: return
        checked = owner
        unlockRetry?.cancel()
        unlockRetry = null
        val previous = operation
        previous?.cancel()
        operation = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            withContext(NonCancellable) {
                try {
                    // A pending ROOT manager may take time to unbind. Do not delay the opt-out behind it.
                    if (session.setTouchMode(owner, null)) selection.value = null
                } catch (_: IOException) {
                    previous?.join()
                    clicks.unavailable(owner, "计数已停止，但未能关闭自动恢复，请重试")
                }
            }
        }
    }

    /** Recheck the real manager even for a saved choice. A new selection replaces, never falls back to, the old one. */
    private fun start(owner: ClickOwner, requested: TouchMode?) {
        checked = owner
        unlockRetry?.cancel()
        unlockRetry = null
        val previous = operation
        previous?.cancel()
        operation = scope.launch {
            previous?.join()
            try {
                runReader(owner, requested)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: IOException) {
                clicks.unavailable(owner, "无法保存触摸计数设置，请重试")
            } catch (_: RuntimeException) {
                clicks.unavailable(owner, "无法启动触摸计数，请检查系统授权")
            }
        }
    }

    /** Keep the opt-out accessible even if a server profile temporarily lacks the counter baseline. */
    private suspend fun runReader(owner: ClickOwner, requested: TouchMode?) {
        val saved = session.touchMode(owner)
        if (owner != session.clickOwner()) return
        selection.value = saved
        val mode = requested ?: saved ?: return
        if (clickBaseline(session.profile.value?.totalClickCount) == null) {
            checked = null
            clicks.unavailable(owner, "等待账号点击数加载完成")
            return
        }
        if (saved != null && mode != saved) {
            if (!session.setTouchMode(owner, null)) return
            selection.value = null
        }
        val reader = signals(mode, requested != null).catch { failure ->
            // A lost local IPC connection may be retried on the next unlock or foreground resume. Never loop
            // on a denial, silently switch providers, or let an old task opt back in after a user stop.
            if (failure is ClickUnavailable && failure.retryOnResume && selection.value == mode && checked == owner) {
                checked = null
                scheduleUnlockRetry(owner, mode)
            }
            throw failure
        }
        clicks.run(owner, mode, reader.onEach { signal ->
            if (signal == TouchSignal.Ready && selection.value != mode) {
                if (!session.setTouchMode(owner, mode)) throw CancellationException()
                selection.value = mode
            }
        })
    }

    private fun scheduleUnlockRetry(owner: ClickOwner, mode: TouchMode) {
        val screen = unlocked ?: return
        unlockRetry?.cancel()
        unlockRetry = scope.launch {
            // Wait for the next unlock: immediately on false->true if locked, or after a lock/unlock cycle if awake.
            screen.dropWhile { it }.first { it }
            unlockRetry = null
            if (owner == session.clickOwner() && selection.value == mode && checked == null) {
                restore()
            }
        }
    }
}
