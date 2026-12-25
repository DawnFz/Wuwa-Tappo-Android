package cn.ogay.wta.app

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.PowerManager
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.stateIn

/** Share one lock observer between the visible windows and the optional input reader. */
internal class DeviceScreen(private val app: Context, scope: CoroutineScope) {
    private val power = app.getSystemService(PowerManager::class.java)
    private val keyguard = app.getSystemService(KeyguardManager::class.java)

    /** Recheck system state on the Binder thread too, before accepting an input pulse. */
    fun isUnlocked(): Boolean = power.isInteractive && !keyguard.isKeyguardLocked

    val unlocked = callbackFlow {
        val receiver = object : BroadcastReceiver() {
            /** A broadcast can invalidate the last reading but never grant access by itself. */
            override fun onReceive(context: Context, intent: Intent) {
                trySend(intent.action != Intent.ACTION_SCREEN_OFF && isUnlocked())
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        ContextCompat.registerReceiver(app, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        trySend(isUnlocked())
        awaitClose { app.unregisterReceiver(receiver) }
    }.stateIn(scope, SharingStarted.WhileSubscribed(replayExpirationMillis = 0), false)
}
