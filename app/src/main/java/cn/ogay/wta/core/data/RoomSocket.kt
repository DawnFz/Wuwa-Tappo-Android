package cn.ogay.wta.core.data

import cn.ogay.wta.core.model.ApiCodes
import cn.ogay.wta.core.model.RoomSnapshot
import cn.ogay.wta.core.model.RoomSyncState
import cn.ogay.wta.core.network.ApiEnvelopeParser
import cn.ogay.wta.core.network.ApiError
import cn.ogay.wta.core.network.ApiErrorKind
import cn.ogay.wta.core.network.ApiResult
import cn.ogay.wta.core.network.HttpErrorMapper
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

/**
 * Socket.IO v2 / Engine.IO v3 room connection. Owns framing, ping handling,
 * reconnect scheduling, room subscription and command acknowledgements; room
 * membership state itself lives in RoomManager.
 */
class RoomSocket(
    private val webSocketFactory: WebSocket.Factory,
    private val baseUrl: String,
    private val token: String?,
    private val rm: String,
    private val subscribeOnConnect: Boolean,
    private val listener: Listener,
    private val scope: CoroutineScope,
    private val canReconnect: () -> Boolean,
    private val networkAvailable: () -> Boolean,
    private val reconnectPolicy: ReconnectPolicy = ReconnectPolicy(),
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    interface Listener {
        fun onConnected()

        fun onDisconnected(reason: String, willRetry: Boolean)

        fun onRoomSnapshot(snapshot: RoomSnapshot)

        /** Legacy listeners still receive failures even when not observing sync phases. */
        fun onSyncChanged(sync: RoomSyncState) {
            sync.error?.let(::onError)
        }

        fun onRoomGone(error: ApiError)

        fun onRoomEvent(event: RoomProtocolEvent)

        fun onAuthFailure()

        fun onError(error: ApiError)
    }

    private val json = Json { isLenient = true; ignoreUnknownKeys = true }
    private val envelopeParser = ApiEnvelopeParser(json)
    private val ackCounter = AtomicInteger(0)
    private val lock = Any()

    @Volatile
    private var ws: WebSocket? = null

    @Volatile
    private var connected = false

    @Volatile
    private var shouldReconnect = false

    private var closed = false
    private var reconnectJob: Job? = null
    private var heartbeatJob: Job? = null
    private val subscription = RoomSubscription(scope, lock, ::nextAckId, ::sendSubscription, listener::onSyncChanged)
    private var pendingWrite: PendingWrite? = null

    /** At most one non-idempotent command may own an acknowledgement on this socket. */
    private class PendingWrite(val id: Int, name: String) {
        val leaving = name == "rl"
        val reporting = name == "cr"
        val result = CompletableDeferred<ApiResult<Unit>>()
    }

    private var connectedWaiter: CompletableDeferred<Boolean>? = null
    private var lastLocalTapMs = 0L

    val isConnected: Boolean
        get() = connected

    fun connect() = synchronized(lock) {
        if (closed) return@synchronized
        shouldReconnect = true
        if (ws == null) doConnect()
    }

    fun reconnectNow() = synchronized(lock) {
        if (closed || connected) return@synchronized
        reconnectPolicy.reset()
        reconnectJob?.cancel()
        reconnectJob = null
        connect()
    }

    /** Used by transient sockets (leaving while disconnected) before [leaveRoom]. */
    suspend fun connectAndAwait(timeoutMs: Long): Boolean {
        if (connected) return true
        if (!canReconnect()) return false
        val waiter = CompletableDeferred<Boolean>()
        synchronized(lock) {
            if (closed) return false
            connectedWaiter?.complete(false)
            connectedWaiter = waiter
            connect()
        }
        val result = withTimeoutOrNull(timeoutMs) { waiter.await() } ?: false
        synchronized(lock) {
            if (connectedWaiter === waiter) connectedWaiter = null
        }
        return result && connected && ws != null
    }

    private fun doConnect() {
        if (!canReconnect()) {
            shouldReconnect = false
            completeWaiter(false)
            return
        }
        val url = RoomProtocol.socketUrl(baseUrl, token, rm)
        if (url == null) {
            listenerError(ApiError(ApiErrorKind.LOCAL, detail = "房间连接地址无效"))
            completeWaiter(false)
            return
        }
        try {
            ws = webSocketFactory.newWebSocket(
                Request.Builder().url(url).build(),
                socketListener,
            )
        } catch (error: RuntimeException) {
            listenerError(ApiError(ApiErrorKind.NETWORK, detail = error.message ?: "无法创建房间连接"))
            completeWaiter(false)
            scheduleReconnect()
        }
    }

    private val socketListener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            // Engine.IO v3 asks the client to send the Socket.IO namespace connect.
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            synchronized(lock) {
                if (webSocket !== ws) return
                handleFrame(webSocket, text)
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            synchronized(lock) {
                if (webSocket === ws) subscription.stop()
            }
            webSocket.close(1000, null)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            synchronized(lock) {
                if (webSocket !== ws) return
                detach(webSocket)
                val description = if (reason.isBlank()) "房间连接已关闭" else "房间连接已关闭：$reason"
                handleDisconnected(description, retry = true)
            }
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            val mapped = mapHandshakeFailure(t, response)
            synchronized(lock) {
                if (webSocket !== ws) return
                detach(webSocket)
                if (mapped.isAuthFailure) {
                    shouldReconnect = false
                    listenerAuthFailure()
                    handleDisconnected("登录状态已失效，请重新登录", retry = false)
                } else {
                    listenerError(mapped)
                    handleDisconnected("连接失败：${mapped.displayText()}", retry = true)
                }
            }
        }
    }

    private fun handleFrame(webSocket: WebSocket, raw: String) {
        when (val frame = RoomProtocol.parseFrame(raw)) {
            is SocketFrame.Open -> {
                // Standard Engine.IO v3 handshake: after OPEN the client connects
                // the default Socket.IO namespace. The server may also push 40
                // proactively; duplicate connected frames are ignored.
                webSocket.send("40")
            }

            SocketFrame.Connected -> onSocketConnected(webSocket)
            SocketFrame.Disconnected -> {
                detach(webSocket)
                webSocket.close(1000, null)
                handleDisconnected("服务器已断开连接", retry = true)
            }

            SocketFrame.Ping -> webSocket.send("3")
            SocketFrame.Pong -> Unit
            SocketFrame.Noop, SocketFrame.Upgrade -> Unit
            is SocketFrame.Event -> if (shouldReconnect) handleEvent(webSocket, frame)
            is SocketFrame.Ack -> if (shouldReconnect) handleAck(frame)
            is SocketFrame.SocketError -> handleSocketError(webSocket, frame.payload)
            is SocketFrame.Malformed -> Unit
        }
    }

    private fun onSocketConnected(webSocket: WebSocket) {
        if (connected || !shouldReconnect || webSocket !== ws) return
        connected = true
        reconnectPolicy.reset()
        reconnectJob?.cancel()
        reconnectJob = null
        startHeartbeat()
        completeWaiter(true)
        if (subscribeOnConnect) subscription.start()
        listenerConnected()
    }

    /** Manual recovery stays on this transport and never touches the leave protocol. */
    fun retryRoomSync(incompleteDesktop: Boolean = false) = synchronized(lock) {
        if (subscribeOnConnect && connected && shouldReconnect && pendingWrite == null) {
            subscription.retryFailed(incompleteDesktop)
        }
    }

    /** A change of ownership invalidates the old public flag, not the desktop snapshot. */
    fun refreshRoster() = synchronized(lock) {
        if (connected && shouldReconnect && subscribeOnConnect) subscription.refreshRoster()
    }

    /** Timers and socket teardown share the lock so a delayed retry cannot cross a disconnect. */
    private fun sendSubscription(name: String, id: Int): Boolean {
        if (!connected || !shouldReconnect || !canReconnect() || !networkAvailable()) return false
        return sendEvent(name, buildJsonObject { put("r", rm) }, id)
    }

    private fun handleEvent(webSocket: WebSocket, frame: SocketFrame.Event) {
        val event = RoomProtocol.parseProtocolEvent(frame)
        if (event == null) {
            if (frame.name == "rt" || frame.name == "rk") refreshRoster()
            return
        }
        if (event is RoomProtocolEvent.ForcedDisconnect) {
            handleForcedDisconnect(webSocket, event.code)
            return
        }
        if (event is RoomProtocolEvent.RoomClosed) {
            shouldReconnect = false
            subscription.stop()
        }
        listenerRoomEvent(event)
        if (frame.name == "rd" && event is RoomProtocolEvent.MemberStates && event.hasAppearance()) {
            subscription.desktopReceived()
        }
    }

    private fun handleForcedDisconnect(webSocket: WebSocket, code: Int?) {
        detach(webSocket)
        shouldReconnect = false
        completeWaiter(false)
        failPending(networkError())
        try {
            webSocket.close(1000, "bye")
        } catch (_: RuntimeException) {
            // The server may already have closed the transport.
        }
        when {
            code == 90002 || (code != null && ApiCodes.isAuthFailure(code)) -> {
                listenerAuthFailure()
                listenerDisconnected("登录状态已失效，请重新登录", retry = false)
            }

            code == 90001 -> listenerDisconnected("服务器已断开连接", retry = false)

            else -> {
                listenerError(
                    ApiError(
                        kind = ApiErrorKind.BUSINESS,
                        code = code,
                        detail = if (code == null) "强制断开响应格式无效" else "服务器已断开连接",
                    ),
                )
                listenerDisconnected("服务器已断开连接", retry = false)
            }
        }
    }

    private fun handleSocketError(webSocket: WebSocket, payload: JsonElement?) {
        val error = RoomProtocol.errorFromSocketPayload(payload, "房间连接错误")
        detach(webSocket)
        try {
            webSocket.close(1000, null)
        } catch (_: RuntimeException) {
            // Already closed by the server.
        }
        completeWaiter(false)
        failPending(networkError())
        if (error.isAuthFailure) {
            shouldReconnect = false
            listenerAuthFailure()
            listenerDisconnected("登录状态已失效，请重新登录", retry = false)
            return
        }
        listenerError(error)
        val retry = shouldReconnect && canReconnect() && (error.kind == ApiErrorKind.RATE_LIMITED || error.code == 10007)
        listenerDisconnected("房间连接错误：${error.displayText()}", retry = retry)
        if (retry) scheduleReconnect()
    }

    private fun handleAck(frame: SocketFrame.Ack) {
        val write = pendingWrite?.takeIf { it.id == frame.id }
        val envelope = RoomProtocol.parseAckEnvelope(
            frame.args.firstOrNull(), requireSocketCode = write?.leaving == false,
        )
        if (write != null) {
            acknowledgeWrite(write, envelope)
            return
        }

        // Only a live request owns its reply. A late cr/management error must not dissolve a room.
        subscription.acknowledge(frame.id) { feed ->
            val error = envelope?.takeUnless { it.isSuccess }?.toError()
            if (error != null && (error.code == ROOM_NOT_FOUND || error.isAuthFailure)) {
                shouldReconnect = false
                subscription.stop()
                if (error.code == ROOM_NOT_FOUND) listenerRoomGone(error) else listenerError(error)
                return@acknowledge error
            }
            when {
                envelope == null -> ApiError(ApiErrorKind.PARSE, detail = "房间资料响应格式无效")
                error != null -> error
                else -> applySnapshot(feed, envelope)
            }
        }
    }

    /** A management ack never changes the roster optimistically; only server data can grant ownership. */
    private fun acknowledgeWrite(write: PendingWrite, envelope: RoomAckEnvelope?) {
        if (write.result.isCompleted) return
        val result = when {
            envelope == null -> ApiResult.Failure(ApiError(ApiErrorKind.PARSE, detail = "房间响应格式无效"))
            envelope.isSuccess -> {
                if (write.leaving) shouldReconnect = false
                ApiResult.Success(Unit)
            }
            else -> {
                val error = envelope.toError()
                if (!write.leaving && !write.reporting && (error.code == ROOM_NOT_FOUND || error.isAuthFailure)) {
                    shouldReconnect = false
                    subscription.stop()
                    // The manager handles authentication failure through the returned command result.
                    if (error.code == ROOM_NOT_FOUND) listenerRoomGone(error)
                }
                ApiResult.Failure(error)
            }
        }
        write.result.complete(result)
    }

    /** A nickname-only or malformed patch cannot satisfy the desktop read. */
    private fun RoomProtocolEvent.hasAppearance(): Boolean = when (this) {
        is RoomProtocolEvent.MemberStates -> patches.any { it.roleId != null }
        is RoomProtocolEvent.MemberUpdated -> patch.roleId != null
        else -> false
    }

    /** A success code without usable data must not mark a subscription ready. */
    private fun applySnapshot(feed: RoomSubscription.Feed, envelope: RoomAckEnvelope): ApiError? {
        val data = envelope.data
        when (feed) {
            RoomSubscription.Feed.Roster -> {
                val snapshot = RoomProtocol.parseRoomSnapshot(data)
                if (snapshot == null || snapshot.roomNo != rm || snapshot.members.isEmpty()) {
                    return ApiError(ApiErrorKind.PARSE, requestId = envelope.requestId, detail = "房间快照数据无效")
                }
                listenerRoomSnapshot(snapshot)
            }
            RoomSubscription.Feed.Desktop -> {
                val event = RoomProtocol.parseDesktopEvent(data)
                if (event == null || !event.hasAppearance()) {
                    return ApiError(ApiErrorKind.PARSE, requestId = envelope.requestId, detail = "房间成员外观数据无效")
                }
                listenerRoomEvent(event)
            }
        }
        return null
    }

    /**
     * Leaves the current room over this socket. The caller must be connected;
     * use a transient socket with [connectAndAwait] when the main one is down.
     */
    suspend fun leaveRoom(
        timeoutMs: Long = LEAVE_ACK_TIMEOUT_MS,
        isCurrent: () -> Boolean = { true },
    ): ApiResult<Unit> = sendCommand("rl", buildJsonObject { put("r", rm) }, timeoutMs, isCurrent)

    /** Validate the caller's grant under the same lock that serializes incoming roster and transfer frames. */
    internal suspend fun manageMember(
        action: RoomMemberAction,
        targetUid: Int,
        isCurrent: () -> Boolean,
    ): ApiResult<Unit> = sendCommand(action.event, buildJsonObject { put("u", targetUid) }, MEMBER_ACK_TIMEOUT_MS) {
        targetUid > 0 && subscription.rosterReady && canReconnect() && networkAvailable() && isCurrent()
    }

    /** A room retained across a login boundary cannot carry the replacement account's reports. */
    internal fun belongsTo(current: String?): Boolean = !current.isNullOrBlank() && token == current

    /** Submit the account's absolute gross total; this is not a room tap or membership change. */
    internal suspend fun reportClicks(
        gross: Long,
        timeoutMs: Long = CLICK_ACK_TIMEOUT_MS,
        isCurrent: () -> Boolean,
    ): ApiResult<Unit> = sendCommand("cr", buildJsonObject { put("num", gross) }, timeoutMs) {
        gross in 1..MAX_CLICK_TOTAL && networkAvailable() && canReconnect() && isCurrent()
    }

    /** Never hold the transport lock across a suspension or retry a write after an uncertain response. */
    private suspend fun sendCommand(
        name: String,
        payload: JsonObject,
        timeoutMs: Long,
        validate: () -> Boolean,
    ): ApiResult<Unit> {
        val write = PendingWrite(nextAckId(), name)
        var reconcile = false
        try {
            synchronized(lock) {
                if (!connected || !shouldReconnect || pendingWrite != null) return write.notSent()
                if (!validate()) return if (write.reporting) write.notSent() else staleRoomAction()
                pendingWrite = write
                if (write.leaving) subscription.stop(leaving = subscribeOnConnect)
                if (!sendEvent(name, payload, write.id)) return write.notSent()
                reconcile = !write.reporting
            }
            val result = withTimeoutOrNull(timeoutMs) { write.result.await() }
                ?: return commandTimeout(write)
            if (result is ApiResult.Failure && result.error.kind != ApiErrorKind.PARSE) reconcile = false
            return result
        } finally {
            synchronized(lock) {
                if (pendingWrite === write) {
                    pendingWrite = null
                    if (connected && shouldReconnect && subscribeOnConnect) {
                        if (write.leaving) subscription.resumeAfterFailedLeave()
                        if (reconcile) subscription.refreshRoster()
                    }
                }
            }
        }
    }

    /** An unsent total is safe to queue, unlike an accepted frame with no reply. */
    private fun PendingWrite.notSent(): ApiResult.Failure = ApiResult.Failure(
        if (reporting) ApiError(ApiErrorKind.LOCAL, detail = "点击数未发送，等待连接恢复") else networkError(),
    )

    /** Do not invite a retry for a mutation whose acknowledgement may merely have been lost. */
    private fun commandTimeout(write: PendingWrite): ApiResult.Failure {
        val detail = when {
            write.reporting -> "本次点击同步未确认，已保留本机记录"
            write.leaving -> "离房结果未确认，请核对房间状态"
            else -> "房间操作超时，请核对最新成员名单"
        }
        return ApiResult.Failure(ApiError(ApiErrorKind.TIMEOUT, detail = detail))
    }

    fun sendTap() {
        if (!connected) return
        val now = nowMs()
        if (now - lastLocalTapMs < TAP_THROTTLE_MS) return
        lastLocalTapMs = now
        sendEvent("rc")
    }

    fun sendEmotion(emoteId: Int): Boolean {
        if (!connected || !subscribeOnConnect || emoteId <= 0) return false
        return sendEvent("re", buildJsonObject { put("e", emoteId) })
    }

    fun sendAppearance(roleId: Int, accessoryId: Int): Boolean {
        if (!connected || roleId <= 0) return false
        val payload = buildJsonObject {
            put("b", roleId)
            if (accessoryId > 0) put("c", accessoryId)
        }
        return sendEvent("rc", payload)
    }

    private fun sendEvent(name: String, payload: JsonObject? = null, ackId: Int? = null): Boolean {
        val socket = ws ?: return false
        val args = if (payload == null) emptyList() else listOf(payload)
        return socket.send(RoomProtocol.encodeEvent(name, args, ackId))
    }

    private fun startHeartbeat() {
        heartbeatJob?.cancel()
        heartbeatJob = scope.launch {
            while (isActive && connected) {
                delay(HEARTBEAT_INTERVAL_MS)
                if (connected) ws?.send("2")
            }
        }
    }

    private fun stopHeartbeat() {
        heartbeatJob?.cancel()
        heartbeatJob = null
    }

    private fun scheduleReconnect() {
        if (!shouldReconnect) return
        if (!canReconnect()) {
            shouldReconnect = false
            return
        }
        if (reconnectJob?.isActive == true) return
        val delayMs = reconnectPolicy.nextDelayMs()
        reconnectJob = scope.launch {
            delay(delayMs)
            synchronized(lock) {
                if (!isActive || closed || !shouldReconnect || connected || ws != null) return@synchronized
                reconnectJob = null
                if (networkAvailable()) doConnect() else scheduleReconnect()
            }
        }
    }

    private fun handleDisconnected(reason: String, retry: Boolean) {
        connected = false
        stopHeartbeat()
        completeWaiter(false)
        failPending(networkError())
        val willRetry = retry && shouldReconnect && canReconnect()
        if (!willRetry && !canReconnect()) shouldReconnect = false
        listenerDisconnected(reason, willRetry)
        if (willRetry) scheduleReconnect()
    }

    private fun detach(webSocket: WebSocket) = synchronized(lock) {
        if (ws !== webSocket) return@synchronized
        if (pendingWrite?.leaving == true) shouldReconnect = false
        ws = null
        connected = false
        subscription.stop()
        stopHeartbeat()
    }

    private fun mapHandshakeFailure(t: Throwable, response: Response?): ApiError {
        if (response != null) {
            val body = runCatching { response.body?.string() }.getOrNull().orEmpty()
            val envelope = body.takeIf { it.isNotBlank() }?.let(envelopeParser::parse)
            return HttpErrorMapper.fromHttpResponse(
                statusCode = response.code,
                headers = response.headers,
                bodyText = body,
                envelope = envelope,
            )
        }
        val io = t as? IOException ?: IOException(t.message ?: "房间连接失败")
        return HttpErrorMapper.fromTransport(io)
    }

    /** Permanently closes this socket; callbacks from the old transport are ignored. */
    fun close() {
        val socket = synchronized(lock) {
            closed = true
            shouldReconnect = false
            connected = false
            reconnectJob?.cancel()
            reconnectJob = null
            subscription.stop()
            stopHeartbeat()
            completeWaiter(false)
            failPending(networkError())
            ws.also { ws = null }
        }
        if (socket != null) {
            try {
                socket.send("41")
                socket.close(1000, "bye")
            } catch (_: RuntimeException) {
                // The transport is already gone.
            }
        }
    }

    private fun failPending(error: ApiError) {
        val pending = synchronized(lock) {
            val current = pendingWrite
            pendingWrite = null
            current
        }
        pending?.result?.complete(ApiResult.Failure(error))
    }

    private fun completeWaiter(result: Boolean) {
        val waiter = synchronized(lock) {
            val current = connectedWaiter
            connectedWaiter = null
            current
        }
        waiter?.complete(result)
    }

    private fun nextAckId(): Int = ackCounter.getAndIncrement()

    private fun networkError(): ApiError =
        ApiError(kind = ApiErrorKind.NETWORK, detail = "房间连接已断开")

    private fun listenerConnected() = listener.onConnected()

    private fun listenerDisconnected(reason: String, retry: Boolean) =
        listener.onDisconnected(reason, retry)

    private fun listenerRoomEvent(event: RoomProtocolEvent) = listener.onRoomEvent(event)

    private fun listenerRoomSnapshot(snapshot: RoomSnapshot) = listener.onRoomSnapshot(snapshot)

    private fun listenerRoomGone(error: ApiError) = listener.onRoomGone(error)

    private fun listenerAuthFailure() = listener.onAuthFailure()

    private fun listenerError(error: ApiError) = listener.onError(error)

    companion object {
        const val ROOM_NOT_FOUND = 80007
        const val HEARTBEAT_INTERVAL_MS = 20_000L
        const val TAP_THROTTLE_MS = 50L
        const val LEAVE_ACK_TIMEOUT_MS = 5_000L
        private const val CLICK_ACK_TIMEOUT_MS = 5_000L
        private const val MEMBER_ACK_TIMEOUT_MS = 8_000L
    }
}
