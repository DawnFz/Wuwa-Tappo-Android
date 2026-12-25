package cn.ogay.wta.core.data

import cn.ogay.wta.core.model.RoomConnectionState
import cn.ogay.wta.core.model.RoomMemberTarget
import cn.ogay.wta.core.model.RoomOwnerSession
import cn.ogay.wta.core.model.RoomRealtimeEvent
import cn.ogay.wta.core.model.RoomSnapshot
import cn.ogay.wta.core.model.RoomSyncState
import cn.ogay.wta.core.model.RoomUiState
import cn.ogay.wta.core.model.UserProfile
import cn.ogay.wta.core.network.ApiError
import cn.ogay.wta.core.network.ApiErrorKind
import cn.ogay.wta.core.network.ApiResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import okhttp3.WebSocket

/** Stale UI is a local rejection, not a network or authentication failure. */
internal fun staleRoomAction() = ApiResult.Failure(ApiError.validation("房间或成员状态已变化，请重新确认"))

/** One-shot feedback, kept separate from member pet animation events. */
enum class RoomManagementFeedback { Removed, Transferred, Unconfirmed }

/**
 * Owns the signed-in user's room membership. REST and owner-management
 * writes are serialized with the shared [WriteGate]; the socket keeps the
 * member list in sync and reconnects with the protocol's backoff ladder.
 */
class RoomManager(
    private val api: RoomApi,
    private val sessionManager: SessionManager,
    private val tokenProvider: () -> String?,
    private val writeGate: WriteGate,
    private val webSocketFactory: WebSocket.Factory,
    private val baseUrl: String,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val networkAvailable: () -> Boolean = { true },
    private val reconnectPolicyFactory: () -> ReconnectPolicy = { ReconnectPolicy() },
    private val invalidateSession: suspend () -> Unit = {
        sessionManager.invalidateCurrentSession()
    },
    private val onRoomExited: suspend () -> Unit = {},
) {
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val operationMutex = Mutex()
    private val lock = Any()

    private val _state = MutableStateFlow(RoomUiState())
    val state: StateFlow<RoomUiState> = _state.asStateFlow()

    private val _events = MutableSharedFlow<RoomRealtimeEvent>(extraBufferCapacity = 8)
    val events: SharedFlow<RoomRealtimeEvent> = _events.asSharedFlow()

    private val _managementFeedback = MutableSharedFlow<RoomManagementFeedback>(extraBufferCapacity = 1)
    val managementFeedback: SharedFlow<RoomManagementFeedback> = _managementFeedback.asSharedFlow()

    @Volatile
    private var generation = 0L

    private var socket: RoomSocket? = null
    private var started = false
    private var restoreKey: String? = null
    private var syncedRoleId = 0
    private var syncedAccessoryId = 0

    /** Starts session/profile observers. Safe to call more than once. */
    fun start() {
        synchronized(lock) {
            if (started) return
            started = true
        }
        scope.launch {
            sessionManager.state.collect { session ->
                if (session is SessionState.SignedOut) onSignedOut()
            }
        }
        scope.launch {
            sessionManager.profile.collect(::onProfile)
        }
    }

    fun createRoom() = launchOperation {
        if (_state.value.inRoom) {
            return@launchOperation ApiResult.Failure(validation("请先离开当前房间"))
        }
        val result = withContext(ioDispatcher) {
            writeGate.exclusive { api.createRoom() }
        }
        when (result) {
            is ApiResult.Failure -> recoverIfAlreadyInRoom(result.error)
            is ApiResult.Success -> {
                val roomNo = result.value
                    ?: return@launchOperation ApiResult.Failure(
                        ApiError(ApiErrorKind.PARSE, detail = "房间响应缺少房间号"),
                    )
                beginSocket(roomNo, notice = "房间已创建，正在连接…")
            }
        }
    }

    fun joinRoom(rawRoomNo: String) = launchOperation {
        if (_state.value.inRoom) {
            return@launchOperation ApiResult.Failure(validation("请先离开当前房间"))
        }
        val roomNo = rawRoomNo.trim()
        if (roomNo.isEmpty() || roomNo.any { it.isWhitespace() }) {
            return@launchOperation ApiResult.Failure(validation("请输入正确的房间号"))
        }
        val result = withContext(ioDispatcher) {
            writeGate.exclusive { api.joinRoom(roomNo) }
        }
        when (result) {
            is ApiResult.Failure -> recoverIfAlreadyInRoom(result.error)
            is ApiResult.Success -> beginSocket(roomNo, notice = "已加入房间，正在连接…")
        }
    }

    fun randomJoin() = launchOperation {
        if (_state.value.inRoom) {
            return@launchOperation ApiResult.Failure(validation("请先离开当前房间"))
        }
        val result = withContext(ioDispatcher) {
            writeGate.exclusive { api.randomJoin() }
        }
        when (result) {
            is ApiResult.Failure -> recoverIfAlreadyInRoom(result.error)
            is ApiResult.Success -> {
                val roomNo = result.value
                    ?: return@launchOperation ApiResult.Failure(
                        ApiError(ApiErrorKind.PARSE, detail = "随机加入响应缺少房间号"),
                    )
                beginSocket(roomNo, notice = "已加入房间，正在连接…")
            }
        }
    }

    /** Use a temporary socket only if disconnected before the command. Never replay an uncertain leave. */
    fun leaveRoom() {
        val gen = generation
        val requested = state.value
        launchOperation {
            val number = requested.roomNo ?: return@launchOperation ApiResult.Failure(validation("当前不在房间中"))
            val stillCurrent = {
                val profile = sessionManager.profile.value
                isCurrent(gen) && requested.selfUid > 0 && profile?.id == requested.selfUid.toLong() &&
                    profile.roomNo.trim() == number && state.value.roomNo == number &&
                    sessionManager.state.value is SessionState.SignedIn
            }
            val result = writeGate.exclusive {
                if (!stillCurrent()) return@exclusive staleRoomAction()
                val active = synchronized(lock) { socket }
                if (active?.isConnected == true) active.leaveRoom(isCurrent = stillCurrent)
                else leaveWithTransientSocket(number, stillCurrent)
            }
            if (!stillCurrent()) return@launchOperation ApiResult.Success(Unit)
            when {
                result is ApiResult.Success -> clearRoom(gen, notice = "已离开房间")
                result is ApiResult.Failure && result.error.code == RoomSocket.ROOM_NOT_FOUND ->
                    clearRoom(gen, notice = "房间不存在或已解散", error = result.error)
            }
            result
        }
    }

    /** Bind the toggle to the rendered owner, not a different room that appeared during a queued write. */
    fun setPublic(isPublic: Boolean, expected: RoomOwnerSession? = state.value.ownerSession) =
        ownerOperation(expected) { owner, _, stillOwner ->
            val result = api.setPublic(owner.roomNo, isPublic)
            if (result is ApiResult.Success) {
                mutate { current ->
                    if (!stillOwner() || current.ownerSession != owner) current else current.copy(
                        isPublic = isPublic,
                        notice = if (isPublic) "房间已设为公开" else "房间已设为私密",
                        error = null,
                    )
                }
            }
            result
        }

    /** No optimistic role changes: the server's `rt`, `rk` and fresh roster drive the UI. */
    fun manageMember(action: RoomMemberAction, target: RoomMemberTarget) =
        ownerOperation(target.room) { owner, active, stillOwner ->
            val result = active.manageMember(action, target.uid) {
                stillOwner() && _state.value.managementTarget(target.uid) == target
            }
            if (owner.matches(sessionManager.profile.value)) {
                managementOutcome(action, result)?.let(_managementFeedback::tryEmit)
            }
            result
        }

    /** Revalidate inside the shared account write lock and again immediately before the socket send. */
    private fun ownerOperation(
        expected: RoomOwnerSession?,
        block: suspend (RoomOwnerSession, RoomSocket, () -> Boolean) -> ApiResult<Unit>,
    ) {
        val gen = generation
        launchOperation {
            writeGate.exclusive {
                val active = synchronized(lock) { socket }
                if (expected == null || active == null) return@exclusive staleRoomAction()
                val sameSession = {
                    isCurrent(gen) && sessionManager.state.value is SessionState.SignedIn &&
                        expected.matches(sessionManager.profile.value)
                }
                val stillOwner = { sameSession() && active.isConnected && _state.value.ownerSession == expected }
                if (!stillOwner()) return@exclusive staleRoomAction()
                val result = block(expected, active, stillOwner)
                // A response from another account must never invalidate or update the current session.
                if (sameSession()) result else ApiResult.Success(Unit)
            }
        }
    }

    /** A successful read after a timeout cannot prove that this specific write succeeded. */
    private fun managementOutcome(action: RoomMemberAction, result: ApiResult<Unit>): RoomManagementFeedback? =
        when (result) {
            is ApiResult.Success -> when (action) {
                RoomMemberAction.Kick -> RoomManagementFeedback.Removed
                RoomMemberAction.Transfer -> RoomManagementFeedback.Transferred
            }
            is ApiResult.Failure -> when (result.error.kind) {
                ApiErrorKind.NETWORK, ApiErrorKind.TIMEOUT, ApiErrorKind.PARSE -> RoomManagementFeedback.Unconfirmed
                else -> null
            }
        }

    /** Recover missing room data without leaving the room or replacing its socket. */
    fun retryRoomSync() {
        val active = synchronized(lock) { socket } ?: return
        val current = _state.value
        if (current.loading || !current.canRetrySync) return
        if (current.missingPublicFlag) active.refreshRoster()
        active.retryRoomSync(current.missingDesktop)
    }

    /** Explicit reconnect for a room kept after a server-initiated disconnect. */
    fun reconnect() {
        val current = _state.value
        val roomNo = current.roomNo ?: return
        val existing = synchronized(lock) { socket }
        if (existing?.isConnected == true) return
        mutate { it.copy(connection = RoomConnectionState.Connecting, error = null, notice = "正在重新连接房间…") }
        if (existing == null) {
            beginSocket(roomNo, notice = "正在重新连接房间…")
        } else {
            existing.reconnectNow()
        }
    }

    /** A null route is transitional; a non-null route without a room socket is the personal lobby. */
    private data class ClickRoute(val room: RoomSocket?)

    /** Share the room connection; only explicitly enabled counting needs a lobby when outside a room. */
    @OptIn(ExperimentalCoroutinesApi::class)
    internal fun clickLinks(owner: ClickOwner): Flow<ClickLink?> =
        combine(state, sessionManager.profile) { room, profile ->
            when {
                owner != sessionManager.clickOwner() || profile == null -> null
                profile.roomNo.trim() != room.roomNo.orEmpty() -> null
                !room.inRoom -> ClickRoute(null)
                room.connection != RoomConnectionState.Connected || room.selfUid.toLong() != owner.uid -> null
                else -> synchronized(lock) { socket?.let(::ClickRoute) }
            }
        }.distinctUntilChanged().flatMapLatest { route ->
            when {
                route == null -> flowOf(null)
                route.room == null -> lobby(owner)
                else -> flowOf(clickLink(owner, route.room, lobby = false))
            }
        }

    /** Revalidate inside RoomSocket's send lock, including a transition that raced a queued write. */
    private fun clickLink(owner: ClickOwner, active: RoomSocket, lobby: Boolean) = ClickLink { total ->
        val caller = currentCoroutineContext()
        active.reportClicks(total) {
            val room = state.value
            val profile = sessionManager.profile.value
            val validRoute = if (lobby) !room.inRoom else room.inRoom && room.selfUid.toLong() == owner.uid &&
                room.connection == RoomConnectionState.Connected && synchronized(lock) { active === socket }
            caller.isActive && validRoute && active.belongsTo(tokenProvider()) &&
                owner == sessionManager.clickOwner() && profile != null &&
                profile.roomNo.trim() == room.roomNo.orEmpty() &&
                (clickBaseline(profile.totalClickCount) ?: Long.MAX_VALUE) < total
        }
    }

    /** The user id is only a handshake parameter. No room subscription, restoration or leave is issued. */
    private fun lobby(owner: ClickOwner): Flow<ClickLink?> = callbackFlow {
        val token = tokenProvider()?.takeIf { it.isNotBlank() } ?: throw CancellationException()
        val valid = {
            isActive && owner == sessionManager.clickOwner() && tokenProvider() == token &&
                !state.value.inRoom && sessionManager.profile.value?.roomNo.isNullOrBlank()
        }
        lateinit var active: RoomSocket
        val callbacks = object : RoomSocket.Listener by noOpListener {
            override fun onConnected() {
                if (valid()) trySend(clickLink(owner, active, lobby = true))
            }

            override fun onDisconnected(reason: String, willRetry: Boolean) {
                trySend(null)
                if (!willRetry && valid()) close(ClickReportingStopped("服务器已关闭点击同步连接"))
            }

            override fun onAuthFailure() {
                if (valid()) scope.launch { sessionManager.invalidateClickOwner(owner) }
            }
        }
        active = RoomSocket(
            webSocketFactory, baseUrl, token, owner.uid.toString(), subscribeOnConnect = false,
            listener = callbacks, scope = this, canReconnect = valid, networkAvailable = networkAvailable,
            reconnectPolicy = reconnectPolicyFactory(),
        )
        trySend(null)
        active.connect()
        awaitClose { active.close() }
    }

    fun sendTap() {
        synchronized(lock) { socket }?.sendTap()
    }

    fun sendEmotion(emoteId: Int): Boolean =
        synchronized(lock) { socket }?.sendEmotion(emoteId) == true

    fun clearMessages() {
        mutate { it.copy(error = null, notice = null) }
    }

    /** Stops observers and sockets; process-scoped managers normally live for the app lifetime. */
    fun shutdown() {
        detachSocket()
        scope.cancel()
    }

    private fun launchOperation(block: suspend () -> ApiResult<Unit>) {
        scope.launch {
            if (!operationMutex.tryLock()) return@launch
            mutate { it.copy(loading = true, error = null, notice = null) }
            try {
                val result = block()
                if (result is ApiResult.Failure) {
                    if (result.error.isAuthFailure) {
                        handleAuthFailure(result.error)
                    } else {
                        mutate { it.copy(error = result.error) }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                mutate {
                    it.copy(
                        error = ApiError(
                            ApiErrorKind.LOCAL,
                            detail = error.message ?: "房间操作失败，请稍后重试",
                        ),
                    )
                }
            } finally {
                mutate { it.copy(loading = false) }
                operationMutex.unlock()
            }
        }
    }

    private suspend fun recoverIfAlreadyInRoom(error: ApiError): ApiResult<Unit> {
        if (error.code != ROOM_ALREADY_JOINED) return ApiResult.Failure(error)
        val profile = withContext(ioDispatcher) {
            when (val restored = sessionManager.ensureProfile(force = true)) {
                is ApiResult.Success -> ApiResult.Success(restored.value.roomNo.trim())
                is ApiResult.Failure -> restored
            }
        }
        val roomNo = when (profile) {
            is ApiResult.Failure -> return profile
            is ApiResult.Success -> profile.value
        }
        if (roomNo.isBlank()) {
            return ApiResult.Failure(
                ApiError(
                    kind = ApiErrorKind.BUSINESS,
                    code = error.code,
                    serverMessage = listOfNotNull(
                        error.serverMessage?.takeIf { it.isNotBlank() },
                        "未获取到当前房间号，请稍后重试",
                    ).joinToString("；"),
                    requestId = error.requestId,
                ),
            )
        }
        return beginSocket(roomNo, notice = "已恢复当前房间，正在连接…")
    }

    private fun beginSocket(
        roomNo: String,
        notice: String,
    ): ApiResult<Unit> {
        val token = tokenProvider()
        val uid = currentSelfUid()
        if (token.isNullOrBlank() || uid <= 0) {
            val error = ApiError(ApiErrorKind.AUTH, detail = "登录状态无效，请重新登录")
            mutate { it.copy(connection = RoomConnectionState.Disconnected, error = error) }
            return ApiResult.Failure(error)
        }
        val profile = sessionManager.profile.value
        val previous = _state.value
        val sameRoom = previous.roomNo == roomNo && previous.selfUid == uid
        val oldSocket: RoomSocket?
        val newSocket: RoomSocket
        val gen: Long
        synchronized(lock) {
            gen = ++generation
            oldSocket = socket
            newSocket = RoomSocket(
                webSocketFactory = webSocketFactory,
                baseUrl = baseUrl,
                token = token,
                rm = roomNo,
                subscribeOnConnect = true,
                listener = listenerFor(gen),
                scope = scope,
                canReconnect = { sessionManager.state.value is SessionState.SignedIn },
                networkAvailable = networkAvailable,
                reconnectPolicy = reconnectPolicyFactory(),
            )
            socket = newSocket
            syncedRoleId = profile?.character?.id ?: 0
            syncedAccessoryId = profile?.accessory?.id ?: 0
        }
        oldSocket?.close()
        mutate { state ->
            if (!isCurrent(gen)) return@mutate state
            state.copy(
                roomNo = roomNo,
                isPublic = null,
                ownerUid = 0,
                members = if (sameRoom) state.members else emptyList(),
                connection = RoomConnectionState.Connecting,
                sync = RoomSyncState(),
                error = null,
                notice = notice,
                selfUid = uid,
            )
        }
        scope.launch {
            if (!isCurrent(gen)) return@launch
            sessionManager.updateRoomNo(roomNo)
            sessionManager.profile.value?.let(::syncAppearanceIfNeeded)
        }
        newSocket.connect()
        return ApiResult.Success(Unit)
    }

    private suspend fun leaveWithTransientSocket(roomNo: String, stillCurrent: () -> Boolean): ApiResult<Unit> {
        val token = tokenProvider()
            ?: return ApiResult.Failure(
                ApiError(ApiErrorKind.AUTH, detail = "登录状态无效，请重新登录"),
            )
        val transient = RoomSocket(
            webSocketFactory = webSocketFactory,
            baseUrl = baseUrl,
            token = token,
            rm = roomNo,
            subscribeOnConnect = false,
            listener = noOpListener,
            scope = scope,
            canReconnect = { sessionManager.state.value is SessionState.SignedIn },
            networkAvailable = networkAvailable,
            reconnectPolicy = reconnectPolicyFactory(),
        )
        return try {
            if (!transient.connectAndAwait(CONNECT_TIMEOUT_MS)) {
                ApiResult.Failure(
                    ApiError(
                        kind = ApiErrorKind.NETWORK,
                        detail = "无法连接房间，请检查网络后重试",
                    ),
                )
            } else {
                transient.leaveRoom(isCurrent = stillCurrent)
            }
        } finally {
            transient.close()
        }
    }

    private fun listenerFor(gen: Long) = object : RoomSocket.Listener {
        override fun onConnected() {
            if (!isCurrent(gen)) return
            mutate { state ->
                state.copy(
                    connection = RoomConnectionState.Connected,
                    notice = null,
                    error = null,
                )
            }
            sessionManager.profile.value?.let(::syncAppearanceIfNeeded)
        }

        override fun onDisconnected(reason: String, willRetry: Boolean) {
            if (!isCurrent(gen)) return
            mutate { state ->
                state.copy(
                    connection = if (willRetry) {
                        RoomConnectionState.Reconnecting
                    } else {
                        RoomConnectionState.Disconnected
                    },
                    members = emptyList(),
                    ownerUid = 0,
                    isPublic = null,
                    sync = RoomSyncState(),
                    notice = reason,
                )
            }
        }

        /** Ignore a delayed timer from a socket already replaced by a new room. */
        override fun onSyncChanged(sync: RoomSyncState) {
            mutate { if (isCurrent(gen)) it.copy(sync = sync) else it }
        }

        override fun onRoomSnapshot(snapshot: RoomSnapshot) {
            if (!isCurrent(gen)) return
            mutate { state ->
                if (!isCurrent(gen) || state.roomNo != snapshot.roomNo) {
                    state
                } else {
                    RoomStateReducer.snapshot(state, snapshot).copy(notice = null)
                }
            }
        }

        override fun onRoomGone(error: ApiError) {
            if (!isCurrent(gen)) return
            scope.launch { clearRoom(gen, notice = "房间不存在或已解散", error = error) }
        }

        override fun onRoomEvent(event: RoomProtocolEvent) {
            if (!isCurrent(gen)) return
            handleProtocolEvent(gen, event)
        }

        override fun onAuthFailure() {
            if (!isCurrent(gen)) return
            scope.launch {
                handleAuthFailure(
                    ApiError(ApiErrorKind.AUTH, code = 90002, detail = "登录状态已失效，请重新登录"),
                    gen,
                )
            }
        }

        override fun onError(error: ApiError) {
            if (!isCurrent(gen)) return
            if (error.isAuthFailure) {
                scope.launch { handleAuthFailure(error, gen) }
            } else {
                mutate { it.copy(error = error) }
            }
        }
    }

    private fun handleProtocolEvent(gen: Long, event: RoomProtocolEvent) {
        when (event) {
            is RoomProtocolEvent.RoomClosed -> scope.launch {
                clearRoom(gen, notice = "房间已解散")
            }

            is RoomProtocolEvent.MembersKicked -> {
                val selfUid = _state.value.selfUid
                if (selfUid > 0 && selfUid in event.uids) {
                    scope.launch {
                        clearRoom(gen, notice = "你已被移出房间")
                    }
                } else {
                    mutate { RoomStateReducer.event(it, event) }
                }
            }

            is RoomProtocolEvent.OwnerChanged -> {
                mutate { if (isCurrent(gen)) RoomStateReducer.event(it, event) else it }
                if (event.ownerUid == _state.value.selfUid) {
                    synchronized(lock) { socket?.takeIf { isCurrent(gen) } }?.refreshRoster()
                }
            }

            is RoomProtocolEvent.MembersTapped -> {
                mutate { RoomStateReducer.event(it, event) }
                _events.tryEmit(RoomRealtimeEvent.MembersTapped(event.uids))
            }

            is RoomProtocolEvent.MemberEmote -> {
                _events.tryEmit(RoomRealtimeEvent.MemberEmote(event.uid, event.emoteId))
            }

            else -> mutate { RoomStateReducer.event(it, event) }
        }
    }

    private fun onProfile(profile: UserProfile?) {
        if (profile == null) {
            if (sessionManager.state.value is SessionState.SignedOut) {
                dropRoomState(notice = null, error = null)
            }
            return
        }
        val uid = uidOf(profile.id)
        val previousUid = _state.value.selfUid
        if (previousUid > 0 && previousUid != uid) onSignedOut()
        mutate { if (it.selfUid == uid) it else it.copy(selfUid = uid) }
        val current = _state.value
        if (current.roomNo != null) {
            syncAppearanceIfNeeded(profile)
            return
        }
        val roomNo = profile.roomNo.trim()
        if (roomNo.isEmpty()) return
        val key = "${profile.id}:$roomNo"
        val shouldRestore = synchronized(lock) {
            if (restoreKey == key) {
                false
            } else {
                restoreKey = key
                true
            }
        }
        if (shouldRestore) {
            beginSocket(roomNo, notice = "正在恢复房间…")
        }
    }

    private fun onSignedOut() {
        synchronized(lock) { restoreKey = null }
        dropRoomState(notice = null, error = null)
    }

    private fun syncAppearanceIfNeeded(profile: UserProfile) {
        val roleId = profile.character?.id ?: 0
        val accessoryId = profile.accessory?.id ?: 0
        if (roleId <= 0) return
        val active = synchronized(lock) { socket }
        if (active?.isConnected != true) return
        val changed = synchronized(lock) {
            if (roleId == syncedRoleId && accessoryId == syncedAccessoryId) {
                false
            } else {
                true
            }
        }
        if (changed && active.sendAppearance(roleId, accessoryId)) {
            synchronized(lock) {
                syncedRoleId = roleId
                syncedAccessoryId = accessoryId
            }
        }
    }

    /** Room-exit events may be queued while a replacement connection is already starting. */
    private fun clearRoom(gen: Long, notice: String, error: ApiError? = null) {
        val cleared = detachSocket(gen) ?: return
        synchronized(lock) {
            if (!isCurrent(cleared)) return
            val roomNo = _state.value.roomNo
            val profile = sessionManager.profile.value
            if (roomNo != null && profile != null) restoreKey = "${profile.id}:$roomNo"
            mutate {
                RoomUiState(selfUid = it.selfUid, error = error, notice = notice, rosterRevision = it.rosterRevision)
            }
        }
        scope.launch {
            if (isCurrent(cleared)) sessionManager.updateRoomNo("")
        }
        clearMemberOverlayPositions()
    }

    private fun dropRoomState(notice: String?, error: ApiError?) {
        detachSocket()
        mutate {
            it.copy(
                roomNo = null,
                sync = RoomSyncState(),
                isPublic = null,
                ownerUid = 0,
                members = emptyList(),
                connection = RoomConnectionState.Disconnected,
                loading = false,
                error = error,
                notice = notice,
                selfUid = if (notice == null && error == null) 0 else it.selfUid,
            )
        }
        clearMemberOverlayPositions()
    }

    /** Check and detach atomically, then close outside the manager lock to avoid lock inversion. */
    private fun detachSocket(expectedGeneration: Long? = null): Long? {
        val old: RoomSocket?
        val detached = synchronized(lock) {
            if (expectedGeneration != null && !isCurrent(expectedGeneration)) return null
            old = socket
            socket = null
            ++generation
        }
        old?.close()
        return detached
    }

    private suspend fun handleAuthFailure(error: ApiError, gen: Long? = null) {
        val detached = detachSocket(gen) ?: return
        mutate {
            if (!isCurrent(detached)) return@mutate it
            it.copy(
                roomNo = null,
                sync = RoomSyncState(),
                isPublic = null,
                ownerUid = 0,
                members = emptyList(),
                connection = RoomConnectionState.Disconnected,
                loading = false,
                error = error,
                notice = null,
            )
        }
        if (!isCurrent(detached)) return
        clearMemberOverlayPositions()
        invalidateSession()
    }

    /**
     * Member pet positions are only valid for the room they were dragged in.
     * Clear them on every exit path (leave, kick, room gone, sign-out, auth
     * failure) so the stored map cannot accumulate entries across rooms.
     */
    private fun clearMemberOverlayPositions() {
        scope.launch {
            try {
                onRoomExited()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Best effort: the next room exit retries the clear.
            }
        }
    }

    private fun mutate(block: (RoomUiState) -> RoomUiState) {
        _state.update(block)
    }

    private fun isCurrent(gen: Long): Boolean = gen == generation

    private fun currentSelfUid(): Int = uidOf(sessionManager.profile.value?.id ?: 0L)

    private fun uidOf(id: Long): Int =
        if (id in 1L..Int.MAX_VALUE.toLong()) id.toInt() else 0

    private fun validation(message: String): ApiError = ApiError.validation(message)

    private val noOpListener = object : RoomSocket.Listener {
        override fun onConnected() = Unit

        override fun onDisconnected(reason: String, willRetry: Boolean) = Unit

        override fun onRoomSnapshot(snapshot: RoomSnapshot) = Unit

        override fun onRoomGone(error: ApiError) = Unit

        override fun onRoomEvent(event: RoomProtocolEvent) = Unit

        override fun onAuthFailure() = Unit

        override fun onError(error: ApiError) = Unit
    }

    companion object {
        const val ROOM_ALREADY_JOINED = 80003
        const val CONNECT_TIMEOUT_MS = 8_000L
    }
}
