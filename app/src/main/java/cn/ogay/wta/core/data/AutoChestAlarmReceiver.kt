package cn.ogay.wta.core.data

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import cn.ogay.wta.app.WtaApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Handles one-shot AlarmManager wakeups for opt-in auto chest opening. */
class AutoChestAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != AndroidAutoChestAlarmScheduler.ACTION_WAKE) return
        val pending = goAsync()
        val appContext = context.applicationContext
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                withTimeoutOrNull(WAKE_TIMEOUT_MS) {
                    val container = (appContext as WtaApplication).container
                    if (!container.appSettingsStore.autoOpenChest.first()) {
                        AndroidAutoChestAlarmScheduler(appContext).cancel()
                        return@withTimeoutOrNull
                    }
                    if (container.sessionManager.state.value !is SessionState.SignedIn) {
                        container.sessionManager.restore()
                    }
                    if (container.sessionManager.state.value is SessionState.SignedIn) {
                        container.autoChestOpener.onAlarmWake()
                    }
                }
            } finally {
                pending.finish()
            }
        }
    }

    private companion object {
        const val WAKE_TIMEOUT_MS = 8_500L
    }
}
