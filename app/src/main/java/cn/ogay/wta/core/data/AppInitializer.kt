package cn.ogay.wta.core.data

import cn.ogay.wta.core.network.ApiError
import cn.ogay.wta.core.network.ApiErrorKind
import cn.ogay.wta.core.network.ApiResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

sealed interface InitializationState {
    data object Idle : InitializationState
    data object Running : InitializationState
    /** The repository owns the current catalog; do not pin the startup snapshot after refresh. */
    data object Ready : InitializationState
    data class Failed(val error: ApiError) : InitializationState
}

/**
 * Runs the post-login bootstrap sequentially. The session profile is backed by
 * SessionManager's single-flight cache; a second call cannot issue another
 * /api/frontend/user/me request for the same session.
 */
class AppInitializer(
    private val sessionManager: SessionManager,
    private val catalogRepository: CatalogRepository,
    private val collectionLoader: CollectionLoader,
    private val syncServerClock: (suspend () -> Unit)? = null,
) {
    private val mutex = Mutex()
    private val _state = MutableStateFlow<InitializationState>(InitializationState.Idle)
    val state: StateFlow<InitializationState> = _state.asStateFlow()

    suspend fun initialize(force: Boolean = false) {
        mutex.withLock {
            val current = _state.value
            if (!force && (current == InitializationState.Ready || current is InitializationState.Failed)) {
                return
            }
            _state.value = InitializationState.Running
            try {
                when (val profile = sessionManager.ensureProfile()) {
                    is ApiResult.Failure -> {
                        _state.value = InitializationState.Failed(profile.error)
                        return
                    }

                    is ApiResult.Success -> Unit
                }
                when (val catalog = catalogRepository.ensureLoaded()) {
                    is ApiResult.Failure -> {
                        _state.value = InitializationState.Failed(catalog.error)
                    }

                    is ApiResult.Success -> {
                        collectionLoader.load(force)
                        try {
                            syncServerClock?.invoke()
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            // Server clock sync is retried lazily by the chest bar and overlay.
                        }
                        _state.value = InitializationState.Ready
                    }
                }
            } catch (cancelled: CancellationException) {
                if (_state.value is InitializationState.Running) {
                    _state.value = InitializationState.Idle
                }
                throw cancelled
            } catch (_: Exception) {
                _state.value = InitializationState.Failed(
                    ApiError(kind = ApiErrorKind.LOCAL, detail = "初始化失败，请重试"),
                )
            }
        }
    }

    suspend fun retry() {
        initialize(force = true)
    }

    /**
     * Forces the next [initialize] call to run again. Used when a new signed-in
     * screen is created after logout/login so account-specific collection data
     * cannot be reused for another account.
     */
    suspend fun reset() {
        mutex.withLock {
            _state.value = InitializationState.Idle
        }
    }
}
