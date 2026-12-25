package cn.ogay.wta.input

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import android.os.RemoteException
import cn.ogay.wta.core.data.ClickUnavailable
import com.topjohnwu.superuser.NoShellException
import com.topjohnwu.superuser.Shell
import com.topjohnwu.superuser.ipc.RootService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import rikka.shizuku.Shizuku
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

/** A single live permission check and binding attempt. Never escalate from a denied Shizuku request to ROOT. */
internal class TouchBinding(
    private val context: Context,
    private val mode: TouchMode,
    private val interactive: Boolean,
) : ServiceConnection {
    private val connected = CompletableDeferred<ITouchCounter>()
    private val disconnected = CompletableDeferred<Unit>()
    private val binderDied = Shizuku.OnBinderDeadListener { disconnected.complete(Unit) }
    private val args by lazy {
        Shizuku.UserServiceArgs(ComponentName(context, TouchReader::class.java))
            .daemon(false).processNameSuffix("touch_count").tag("touch_count").version(1)
    }
    private var binding = false
    private var released = false

    /** Each unlocked interval owns a distinct pulse callback; invalidated callbacks cannot enqueue input. */
    fun signals(unlocked: StateFlow<Boolean>, allowed: () -> Boolean): Flow<TouchSignal> = channelFlow {
        val failures = CompletableDeferred<String>()
        launch { throw ClickUnavailable(failures.await()) }
        launch {
            disconnected.await()
            throw readerDisconnected()
        }
        try {
            // A restored task can be created behind the keyguard. Never start a manager there.
            unlocked.first { it && allowed() }
            val reader = withTimeout(45_000L) {
                when (mode) {
                    TouchMode.SHIZUKU -> bindShizuku()
                    TouchMode.ROOT -> bindRoot()
                    TouchMode.WINDOW -> error("Window input does not use privileged services")
                }
                connected.await()
            }
            unlocked.collectLatest { enabled ->
                if (!enabled) {
                    send(TouchSignal.Paused)
                    return@collectLatest
                }
                val grant = currentCoroutineContext()
                val started = CompletableDeferred<Unit>()
                val pulse = object : ITouchPulse.Stub() {
                    /** Lock broadcasts can arrive after the panel has stopped; discard that stale failure as well. */
                    private fun live() = grant.isActive && unlocked.value && allowed()

                    /** Invalidate old callbacks even if the same user service survives a screen lock. */
                    override fun ready() {
                        if (!live()) return
                        trySend(TouchSignal.Ready)
                        started.complete(Unit)
                    }

                    /** Never queue contacts observed while the keyguard was showing. */
                    override fun down() {
                        if (!live()) return
                        if (trySend(TouchSignal.Down).isFailure) failures.complete("计数服务繁忙，已停止")
                    }

                    /** A missing panel is a hard stop, not a request for broader access. */
                    override fun unavailable() {
                        if (live()) failures.complete("无法读取兼容的直触屏，请检查设备和授权")
                    }
                }
                try {
                    if (mode == TouchMode.SHIZUKU && !hasShizukuGrant()) throw ClickUnavailable(SHIZUKU_DENIED)
                    reader.start(pulse)
                    withTimeout(8_000L) { started.await() }
                    awaitCancellation()
                } finally {
                    endIpc { reader.stop() }
                }
            }
        } catch (_: TimeoutCancellationException) {
            throw ClickUnavailable("${mode.label} 授权或读取器启动超时，请检查授权管理器")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: ClickUnavailable) {
            throw failure
        } catch (_: NoShellException) {
            throw ClickUnavailable("未能使用 su，请检查 ROOT 管理器中本应用的授权")
        } catch (_: IOException) {
            throw ClickUnavailable("无法启动 ${mode.label} 计数服务")
        } catch (_: RemoteException) {
            throw readerDisconnected()
        } catch (_: RuntimeException) {
            throw ClickUnavailable("${mode.label} 不可用或未授权")
        } finally {
            released = true
            if (mode == TouchMode.SHIZUKU) Shizuku.removeBinderDeadListener(binderDied)
            if (binding) release()
        }
    }

    /** Distinguish a lost local process from both a server refusal and a denied grant. */
    private fun readerDisconnected() =
        ClickUnavailable("${mode.label} 读取进程已断开，回到应用时重试", retryOnResume = true)

    /** The Shizuku provider can receive its Binder slightly after our activity has resumed. */
    private suspend fun awaitShizuku() {
        val ready = CompletableDeferred<Unit>()
        val listener = Shizuku.OnBinderReceivedListener { ready.complete(Unit) }
        Shizuku.addBinderReceivedListenerSticky(listener)
        try {
            withTimeoutOrNull(4_000L) { ready.await() }
        } finally {
            Shizuku.removeBinderReceivedListener(listener)
        }
    }

    /** Only manual activation may show the Shizuku manager's permission dialog. */
    private suspend fun bindShizuku() {
        if (!Shizuku.pingBinder()) awaitShizuku()
        if (!Shizuku.pingBinder() || Shizuku.isPreV11() || Shizuku.getVersion() < 12) {
            throw ClickUnavailable("请先安装并启动 Shizuku 12 或更新版本")
        }
        Shizuku.addBinderDeadListener(binderDied)
        if (!hasShizukuGrant()) {
            if (!interactive || Shizuku.shouldShowRequestPermissionRationale()) throw ClickUnavailable(SHIZUKU_DENIED)
            val code = requests.incrementAndGet()
            val result = CompletableDeferred<Boolean>()
            val listener = Shizuku.OnRequestPermissionResultListener { request, grant ->
                if (request == code) result.complete(grant == PackageManager.PERMISSION_GRANTED)
            }
            Shizuku.addRequestPermissionResultListener(listener)
            try {
                Shizuku.requestPermission(code)
                if (!result.await() || !hasShizukuGrant()) throw ClickUnavailable(SHIZUKU_DENIED)
            } finally {
                Shizuku.removeRequestPermissionResultListener(listener)
            }
        }
        binding = true
        Shizuku.bindUserService(args, this)
    }

    /** Start the device's su as this app. Only the narrowly scoped Binder reader outlives the shell. */
    private suspend fun bindRoot() {
        val intent = Intent(context, RootTouchService::class.java)
        withContext(Dispatchers.IO) {
            val su = try {
                ProcessBuilder("su").start()
            } catch (_: IOException) {
                throw ClickUnavailable("无法启动本机 su，请检查 ROOT 管理器中本应用的授权")
            }
            try {
                Shell.Builder.create().setTimeout(30).build(su).use { shell ->
                    if (!shell.isRoot) throw ClickUnavailable("未获得 ROOT 授权")
                    val task = withContext(Dispatchers.Main.immediate) {
                        binding = true
                        RootService.bindOrTask(intent, context.mainExecutor, this@TouchBinding)
                    }
                    currentCoroutineContext().ensureActive()
                    if (task != null) shell.execTask(task)
                }
            } finally {
                // Builder verification can fail before it returns a Closeable shell.
                su.destroy()
            }
        }
    }

    /** A late callback after timeout or screen exit may only unbind, never start a reader. */
    override fun onServiceConnected(name: ComponentName, binder: IBinder) {
        if (released) release() else connected.complete(ITouchCounter.Stub.asInterface(binder))
    }

    /** Stop this binding; any later foreground attempt must revalidate the same manager. */
    override fun onServiceDisconnected(name: ComponentName) {
        disconnected.complete(Unit)
    }

    /** Remove the non-daemon service even if the manager died during cancellation. */
    private fun release() {
        endIpc {
            if (mode == TouchMode.ROOT) RootService.unbind(this) else Shizuku.unbindUserService(args, this, true)
        }
    }

    private companion object {
        const val SHIZUKU_DENIED = "未获得 Shizuku 授权，请在授权管理中检查"
        val requests = AtomicInteger(4000)

        /** Check the live binder rather than a locally persisted mode flag. */
        fun hasShizukuGrant(): Boolean = Shizuku.pingBinder() &&
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    }
}
