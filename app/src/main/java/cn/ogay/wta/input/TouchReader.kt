package cn.ogay.wta.input

import android.content.Intent
import android.os.IBinder
import android.os.RemoteException
import com.topjohnwu.superuser.ipc.RootService
import java.io.BufferedReader
import java.io.File
import java.io.IOException
import kotlin.concurrent.thread
import kotlin.system.exitProcess

/** Only teardown is best-effort: a peer might already have gone away, including on process death. */
internal inline fun endIpc(action: () -> Unit) {
    try {
        action()
    } catch (_: RemoteException) {
        // The remote process already disconnected.
    } catch (_: RuntimeException) {
        // The provider or death recipient was already unregistered.
    }
}

/** Non-daemon Shizuku UserService. The same restricted Binder also runs inside the ROOT service. */
class TouchReader : ITouchCounter.Stub() {
    private var active: Reader? = null

    /** There can be only one panel reader, even across a rapid lock/unlock transition. */
    @Synchronized
    override fun start(target: ITouchPulse) {
        stop()
        val next = Reader(target)
        active = next
        thread(name = "touch-counter") { next.run() }
    }

    /** Terminate a blocked read rather than waiting for the next gesture. */
    @Synchronized
    override fun stop() {
        active?.close()
        active = null
    }

    /** Shizuku reserves this transaction to terminate its dedicated UserService process. */
    override fun destroy() {
        stop()
        exitProcess(0)
    }

    /** No application context, session, network client or general-purpose command interface. */
    private class Reader(private val target: ITouchPulse) : IBinder.DeathRecipient {
        @Volatile private var closed = false
        private var process: Process? = null

        /** Inspect capabilities once. Never request a live stream without an explicit verified node. */
        fun run() {
            try {
                target.asBinder().linkToDeath(this, 0)
                val panel = read("-lp") { it.useLines(::touchscreen) } ?: return
                read("-v2", panel) { lines ->
                    // AOSP verbosity 2 prints a header only after the selected device opened.
                    if (lines.readLine() != "add device 1: $panel" || closed) return@read
                    target.ready()
                    val edges = TouchEdges()
                    while (!closed) {
                        val line = lines.readLine() ?: break
                        if (edges.down(line) && !closed) target.down()
                    }
                }
            } catch (_: RemoteException) {
                close()
            } catch (_: IOException) {
                // Missing tool, denied device or interrupted read. Do not expose or log the stream.
            } catch (_: SecurityException) {
                // Respect the platform's decision; never try a different grant.
            } finally {
                if (!closed) endIpc { target.unavailable() }
                close()
                endIpc { target.asBinder().unlinkToDeath(this, 0) }
            }
        }

        /** Run only the fixed system tool with separate arguments, never through an interactive shell. */
        private fun <T> read(vararg args: String, consume: (BufferedReader) -> T): T? {
            val child = synchronized(this) {
                if (closed) return null
                ProcessBuilder("/system/bin/getevent", *args).redirectError(File("/dev/null")).start().also {
                    process = it
                }
            }
            return try {
                child.inputStream.bufferedReader().use(consume)
            } finally {
                child.destroy()
                synchronized(this) { process = null }
            }
        }

        /** A vanished client must not leave a worker on the lock screen. */
        override fun binderDied() = close()

        /** Invalidate the callback before breaking a blocking read. */
        @Synchronized
        fun close() {
            closed = true
            process?.destroy()
            process = null
        }
    }
}

/** Bound only via libsu after a user grant; not an exported Android service. */
class RootTouchService : RootService() {
    private val reader = TouchReader()

    /** Expose exactly the same limited operations as the Shizuku backend. */
    override fun onBind(intent: Intent): IBinder = reader

    /** libsu owns the root process and terminates it after the last unbind. */
    override fun onDestroy() {
        reader.stop()
        super.onDestroy()
    }
}
