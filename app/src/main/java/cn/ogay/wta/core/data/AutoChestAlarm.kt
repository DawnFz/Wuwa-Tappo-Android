package cn.ogay.wta.core.data

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent

/** Abstraction over AlarmManager so JVM tests can verify schedule/cancel behavior deterministically. */
internal interface AutoChestAlarmScheduler {
    fun scheduleAt(triggerElapsedMs: Long)
    fun cancel()
}

/**
 * Schedules a single low-power ELAPSED_REALTIME_WAKEUP alarm using
 * [AlarmManager.setAndAllowWhileIdle], requiring no exact-alarm permission,
 * Service or ongoing notification.
 */
internal class AndroidAutoChestAlarmScheduler(
    private val context: Context,
) : AutoChestAlarmScheduler {
    private val appContext = context.applicationContext
    private val alarmManager: AlarmManager?
        get() = appContext.getSystemService(AlarmManager::class.java)

    override fun scheduleAt(triggerElapsedMs: Long) {
        val manager = alarmManager ?: return
        val pending = pendingIntent(create = true) ?: return
        try {
            manager.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerElapsedMs, pending)
        } catch (_: SecurityException) {
            // Keep running via in-process coroutines if a ROM blocks wakeup alarms.
        }
    }

    override fun cancel() {
        val pending = pendingIntent(create = false) ?: return
        alarmManager?.cancel(pending)
        pending.cancel()
    }

    private fun pendingIntent(create: Boolean): PendingIntent? {
        val flags = if (create) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        } else {
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        }
        val intent = Intent(appContext, AutoChestAlarmReceiver::class.java).setAction(ACTION_WAKE)
        return PendingIntent.getBroadcast(appContext, REQUEST_CODE, intent, flags)
    }

    companion object {
        const val ACTION_WAKE = "cn.ogay.wta.action.AUTO_CHEST_WAKE"
        private const val REQUEST_CODE = 3001
    }
}
