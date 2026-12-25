package cn.ogay.wta.app

import android.app.Activity
import android.app.ActivityManager

/** Toggles whether this activity's task card appears in Android Recents. */
internal fun Activity.applyExcludeFromRecents(exclude: Boolean) {
    val manager = getSystemService(ActivityManager::class.java) ?: return
    val currentTaskId = taskId
    if (currentTaskId == -1) return
    try {
        manager.appTasks
            .firstOrNull { task ->
                val info = runCatching { task.taskInfo }.getOrNull() ?: return@firstOrNull false
                info.taskId == currentTaskId
            }
            ?.setExcludeFromRecents(exclude)
    } catch (_: RuntimeException) {
        // Ignore framework/OEM races when the task is already closing.
    }
}
