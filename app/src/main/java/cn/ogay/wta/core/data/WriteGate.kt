package cn.ogay.wta.core.data

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * One lock shared by all account mutations (appearance, presets, favorites,
 * synthesis, redeem) so two writes cannot race and overwrite one another.
 */
class WriteGate {
    private val mutex = Mutex()

    suspend fun <T> exclusive(block: suspend () -> T): T = mutex.withLock { block() }
}
