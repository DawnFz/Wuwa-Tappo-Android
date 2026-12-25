package cn.ogay.wta.overlay

import cn.ogay.wta.core.model.AppearanceSelection
import cn.ogay.wta.core.model.OutfitMode
import cn.ogay.wta.core.model.PetOverlayConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** A local preview is scoped to one visible session and the unmodified server outfit. */
internal data class RotationKey(val accountId: Long, val source: AppearanceSelection, val mode: OutfitMode) {
    companion object {
        /** Inactive windows have no timer, including when temporarily hidden or locked. */
        fun active(config: PetOverlayConfig, visible: Boolean, accountId: Long, source: AppearanceSelection): RotationKey? =
            if (config.enabled && config.rotateLocally && visible && accountId > 0) {
                RotationKey(accountId, source, config.outfitMode)
            } else {
                null
            }
    }
}

/** A cancellable half-hour delay, without an alarm, wake lock or catch-up actions. */
internal class PetRotation(private val scope: CoroutineScope, private val onTick: (RotationKey) -> Unit) {
    private var active: RotationKey? = null
    private var timer: Job? = null

    /** Return whether the previous preview should be discarded. */
    fun update(next: RotationKey?): Boolean {
        if (active == next) return false
        active = next
        timer?.cancel()
        timer = next?.let { key ->
            scope.launch {
                while (isActive) {
                    delay(30 * 60 * 1_000L)
                    onTick(key)
                }
            }
        }
        return true
    }
}
