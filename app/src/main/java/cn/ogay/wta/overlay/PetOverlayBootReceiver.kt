package cn.ogay.wta.overlay

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import cn.ogay.wta.app.WtaApplication
import cn.ogay.wta.core.data.SessionState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Best-effort window restoration only. Never request or restore input privileges on boot. */
class PetOverlayBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED &&
            intent.action != Intent.ACTION_MY_PACKAGE_REPLACED
        ) {
            return
        }
        val afterBoot = intent.action == Intent.ACTION_BOOT_COMPLETED
        if (!afterBoot) {
            // Clean up local statuses left by older installations; no new notification is posted.
            val notifications = context.getSystemService(NotificationManager::class.java)
            for (id in 2001..2003) notifications.cancel(id)
        }
        val pending = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).launch {
            try {
                val container = (context.applicationContext as WtaApplication).container
                val config = container.petOverlayStore.config.first()
                if (config.shouldRestore(afterBoot)) {
                    container.overlays.showSelf()
                }
                if (container.appSettingsStore.autoOpenChest.first()) {
                    withContext(Dispatchers.IO) {
                        withTimeoutOrNull(8_000L) {
                            if (container.sessionManager.state.value !is SessionState.SignedIn) {
                                container.sessionManager.restore()
                            }
                            if (container.sessionManager.state.value is SessionState.SignedIn) {
                                container.autoChestOpener.onAlarmWake()
                            }
                        }
                    }
                }
            } finally {
                pending.finish()
            }
        }
    }
}
