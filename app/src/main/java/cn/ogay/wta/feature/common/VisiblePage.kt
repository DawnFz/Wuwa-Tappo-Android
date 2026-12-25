package cn.ogay.wta.feature.common

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/** Stop expensive page observers on tab changes as well as when the activity stops. */
internal fun LifecycleOwner.observeVisiblePage(visible: Flow<Boolean>, observe: suspend () -> Unit) {
    lifecycleScope.launch {
        repeatOnLifecycle(Lifecycle.State.STARTED) {
            visible.collectWhileVisible(observe)
        }
    }
}

/** Cancel the entire projection, not just delivery of already-built rows, when switching tabs. */
internal suspend fun Flow<Boolean>.collectWhileVisible(observe: suspend () -> Unit) {
    distinctUntilChanged().collectLatest { selected ->
        if (selected) observe()
    }
}
