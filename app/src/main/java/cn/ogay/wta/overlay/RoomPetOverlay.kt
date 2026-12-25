package cn.ogay.wta.overlay

import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.provider.Settings
import android.view.WindowManager
import cn.ogay.wta.R
import cn.ogay.wta.app.AppContainer
import cn.ogay.wta.core.data.MemberAnchors
import cn.ogay.wta.core.data.MemberPosition
import cn.ogay.wta.core.data.RoomOverlayConfig
import cn.ogay.wta.core.data.SessionState
import cn.ogay.wta.core.model.CatalogIndex
import cn.ogay.wta.core.model.PetOverlayConfig
import cn.ogay.wta.core.model.RoomConnectionState
import cn.ogay.wta.core.model.RoomMember
import cn.ogay.wta.core.model.RoomRealtimeEvent
import cn.ogay.wta.core.model.RoomUiState
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Displays the current room's draggable member windows independently of the self pet. */
internal class RoomPetOverlay(context: Context, container: AppContainer, onClosed: () -> Unit) :
    OverlayOwner(context, container, onClosed) {
    private var currentState = RoomUiState()
    private var currentIndex: CatalogIndex? = null
    private val windows = LinkedHashMap<Int, MemberWindow>()
    private val layout = MemberLayoutCache()
    private val burnIn = BurnInTicker(scope, onStep = ::stepBurnIn)
    private var burnInStep = 0
    private var bubbleOffsetIndex = 0
    private var overlayConfig: RoomOverlayConfig? = null
    private var petOverlayConfig = PetOverlayConfig()
    private var memberPositions = MemberAnchors()

    /** Repack when the display configuration changes, not when an Activity rotates. */
    override fun onConfigurationChanged(newConfig: Configuration) {
        if (stopping) return
        burnIn.setActive(false)
        burnInStep = 0
        windows.values.forEach {
            it.glide.cancel()
            it.drag = null
            it.baseStep = 0
        }
        removeBubbles()
        updateVisibility()
    }

    /** Remove every member and any associated transient bubble. */
    override fun releaseWindows() = removeAllWindows()

    /** The room session is authoritative; no window may outlive it. */
    override fun start() {
        scope.launch {
            container.roomManager.state.collect { state ->
                onRoomState(state)
            }
        }
        scope.launch {
            container.roomManager.events.collect { event ->
                onRealtimeEvent(event)
            }
        }
        scope.launch {
            container.catalogRepository.index.collect { index ->
                if (index == null || index === currentIndex || stopping) return@collect
                currentIndex = index
                windows.values.forEach(::clearArtwork)
                updateVisibility()
            }
        }
        scope.launch {
            container.sessionManager.state.collect { state ->
                if (state is SessionState.SignedOut) requestStop()
            }
        }
        scope.launch {
            container.roomOverlayStore.layout.collect { (config, positions) ->
                overlayConfig = config
                memberPositions = positions
                updateVisibility()
            }
        }
        scope.launch {
            container.petOverlayStore.config.collect(::onPetOverlayConfig)
        }
        scope.launch {
            container.petWindows.hidden.collect { updateVisibility() }
        }
        scope.launch {
            container.petWindows.selfBounds.collect { updateVisibility() }
        }
    }

    private fun onRoomState(state: RoomUiState) {
        if (stopping) return
        if (state.roomNo == null) {
            requestStop()
            return
        }
        // A transient addView failure should still be retried on a later room event.
        if (currentState.samePetWindows(state) && windows.values.all { it.attached }) return
        currentState = state
        updateVisibility()
    }

    private fun onRealtimeEvent(event: RoomRealtimeEvent) {
        if (stopping || container.petWindows.hidden.value) return
        when (event) {
            is RoomRealtimeEvent.MembersTapped -> {
                if (!overlayAllowed) return
                event.uids.forEach { uid -> windows[uid]?.view?.tap() }
            }

            is RoomRealtimeEvent.MemberEmote -> showMemberEmote(event.uid, event.emoteId)
        }
    }

    /** Synchronize visibility without discarding saved member anchors. */
    override fun updateVisibility() {
        if (stopping) return
        val config = overlayConfig ?: return
        val desired = currentState.petMembers(config)
        if (desired.isEmpty()) {
            removeAllWindows()
            return
        }
        val iterator = windows.entries.iterator()
        while (iterator.hasNext()) {
            val (uid, window) = iterator.next()
            if (uid in desired) continue
            iterator.remove()
            removeMemberWindow(window)
            if (stopping) return
        }
        if (!overlayAllowed || container.petWindows.hidden.value || !Settings.canDrawOverlays(this)) {
            burnIn.setActive(false)
            for (window in windows.values) {
                if (window.attached || window.failed) detachMemberWindow(window)
                if (stopping) return
            }
            return
        }
        syncWindows(desired)
    }

    private fun onPetOverlayConfig(config: PetOverlayConfig) {
        if (stopping) return
        val previous = petOverlayConfig
        petOverlayConfig = config.sanitized()
        if (previous.burnInShift != petOverlayConfig.burnInShift) {
            burnIn.setActive(false)
            burnInStep = 0
            windows.values.forEach {
                it.glide.cancel()
                it.baseStep = 0
            }
            updateVisibility()
            return
        }
        if (previous.sizePercent != petOverlayConfig.sizePercent) updateVisibility()
        if (!stopping && previous.opacityPercent != petOverlayConfig.opacityPercent) updateMemberOpacity()
    }

    private fun updateMemberOpacity() {
        val alpha = petOverlayConfig.opacity
        windows.values.forEach { window ->
            if (window.params.alpha != alpha) {
                window.params.alpha = alpha
                if (window.attached) updateOverlayLayout(window.view, window.params)
            }
            val bubble = window.bubbleView
            val bubbleParams = window.bubbleParams
            if (bubble != null && bubbleParams != null && bubbleParams.alpha != alpha) {
                bubbleParams.alpha = alpha
                updateOverlayLayout(bubble, bubbleParams)
            }
        }
    }

    /** Repack only when geometry changes; labels and artwork still update on every relevant patch. */
    private fun syncWindows(desired: Map<Int, RoomMember>) {
        val size = RoomPetOverlayGeometry.memberSize(petOverlayConfig, density)
        val area = currentArea()
        val dragging = buildMap {
            for (window in windows.values) {
                val drag = window.drag ?: continue
                if (!drag.belongsTo(area)) {
                    window.drag = null
                    continue
                }
                put(window.uid, PetOverlayGeometry.PixelPoint(drag.x, drag.y))
            }
        }
        val positions = layout.positions(
            desired.keys, area, size, density, container.petWindows.selfBounds.value,
            memberPositions.forOrientation(area.landscape), dragging,
        )
        for (member in desired.values) {
            if (stopping) return
            val window = windows.getOrPut(member.uid) { createMemberWindow(member, size) }
            val basePosition = positions.getValue(member.uid)
            val target = if (window.drag == null && petOverlayConfig.burnInShift) {
                BurnInShift.pointFor(
                    anchor = basePosition,
                    area = area,
                    size = size,
                    density = density,
                    stepCount = (burnInStep - window.baseStep).coerceAtLeast(0),
                    reverse = (member.uid and 1) != 0,
                )
            } else {
                basePosition
            }
            updateMemberWindow(window, member, target, size)
        }
        burnIn.setActive(petOverlayConfig.burnInShift && windows.values.any { it.attached })
    }

    private fun stepBurnIn() {
        if (stopping || !petOverlayConfig.burnInShift || !overlayAllowed || container.petWindows.hidden.value) return
        if (windows.values.none { it.attached }) {
            burnIn.setActive(false)
            return
        }
        val size = RoomPetOverlayGeometry.memberSize(petOverlayConfig, density)
        val area = currentArea()
        val dragging = buildMap {
            for (window in windows.values) {
                val drag = window.drag ?: continue
                if (drag.belongsTo(area)) put(window.uid, PetOverlayGeometry.PixelPoint(drag.x, drag.y))
            }
        }
        val positions = layout.positions(
            windows.keys, area, size, density, container.petWindows.selfBounds.value,
            memberPositions.forOrientation(area.landscape), dragging,
        )
        burnInStep++
        for (window in windows.values) {
            if (!window.attached || window.drag != null || window.bubbleView != null) continue
            val base = positions[window.uid] ?: continue
            val target = BurnInShift.pointFor(
                anchor = base,
                area = area,
                size = size,
                density = density,
                stepCount = (burnInStep - window.baseStep).coerceAtLeast(0),
                reverse = (window.uid and 1) != 0,
            )
            window.glide.glideTo(window.params.x, window.params.y, target.x, target.y) { x, y ->
                if (!stopping && window.attached && window.drag == null) {
                    window.params.x = x
                    window.params.y = y
                    updateOverlayLayout(window.view, window.params)
                }
            }
        }
    }

    private fun createMemberWindow(member: RoomMember, size: PetOverlayGeometry.PixelSize): MemberWindow {
        val view = PetView(this).apply {
            setMemberMode(true)
            setStatus(getString(R.string.overlay_status_loading))
        }
        val params = OverlayWindowSupport.overlayParams(
            size = size,
            touchable = true,
            alpha = petOverlayConfig.opacity,
            title = OverlayWindowSupport.TITLE_ROOM_PET_PREFIX + member.uid,
        )
        return MemberWindow(uid = member.uid, view = view, params = params).apply {
            view.setListener(this)
        }
    }

    private fun updateMemberWindow(
        window: MemberWindow,
        member: RoomMember,
        position: PetOverlayGeometry.PixelPoint,
        size: PetOverlayGeometry.PixelSize,
    ) {
        window.setName(member)
        val params = window.params
        // A live drag already supplies its own anchor, clamped to the current bounds.
        val moved = params.x != position.x || params.y != position.y
        val resized = params.width != size.width || params.height != size.height
        if (moved || resized) {
            window.glide.cancel()
            removeBubble(window)
            params.width = size.width
            params.height = size.height
            if (moved) {
                params.x = position.x
                params.y = position.y
            }
            if (window.attached) updateOverlayLayout(window.view, params)
        }
        if (stopping) return
        if (!window.attached) {
            if (!addOverlayView(window.view, params)) return
            window.attached = true
        }

        val index = currentIndex
        if (index == null) {
            window.view.setStatus(getString(R.string.overlay_status_loading))
            return
        }
        val key = SpriteKey(
            roleId = member.roleId,
            accessoryId = member.accessoryId,
            width = size.width,
            height = size.height,
            catalogFetchedAt = index.catalog.fetchedAtEpochMs,
        )
        ensureMemberArtwork(window, key)
    }

    /** Share the same guarded load path between room updates and retries from the member window. */
    private fun ensureMemberArtwork(window: MemberWindow, key: SpriteKey) {
        if (window.loadingKey == key || window.loadedKey == key) return
        val index = currentIndex ?: return
        window.loadJob?.cancel()
        window.loadGeneration++
        val generation = window.loadGeneration
        if (window.displayedRoleId != key.roleId ||
            window.displayedAccessoryId != key.accessoryId
        ) {
            window.view.clearSprites()
            window.displayedRoleId = -1
            window.displayedAccessoryId = -1
        }
        window.loadedKey = null
        window.loadingKey = key
        window.failed = false
        window.view.setStatus(getString(R.string.overlay_status_loading))
        window.loadJob = scope.launch {
            val artwork = PetArtworkLoader.load(
                index = index,
                imageStore = container.imageStore,
                onMissingAsset = container.catalogRepository::onMissingAsset,
                characterId = key.roleId,
                accessoryId = key.accessoryId,
                width = key.width,
            )
            if (generation != window.loadGeneration ||
                stopping ||
                windows[window.uid] !== window
            ) {
                return@launch
            }
            window.loadingKey = null
            window.loadedKey = key
            if (artwork == null) {
                window.failed = true
                window.displayedRoleId = -1
                window.displayedAccessoryId = -1
                window.view.clearSprites()
                window.view.setStatus(getString(R.string.overlay_status_error), isError = true)
            } else {
                window.failed = false
                window.displayedRoleId = key.roleId
                window.displayedAccessoryId = key.accessoryId
                window.view.setSprites(artwork)
                window.view.setStatus("")
            }
        }
    }

    private fun showMemberEmote(uid: Int, emoteId: Int) {
        if (stopping || !overlayAllowed || emoteId <= 0) return
        if (currentState.connection != RoomConnectionState.Connected) return
        val window = windows[uid] ?: return
        if (!window.attached) return
        val url = currentIndex?.emote(emoteId)?.image?.url ?: return
        removeBubble(window)
        val generation = window.bubbleGeneration
        val target = PetOverlayGeometry.emoteBubbleImageSize(window.params.width, member = true)
        window.bubbleJob = scope.launch {
            val bitmap = container.imageStore.load(url, target, target)
                ?: return@launch
            if (generation != window.bubbleGeneration ||
                stopping ||
                !overlayAllowed ||
                !window.attached ||
                windows[uid] !== window ||
                currentState.connection != RoomConnectionState.Connected
            ) {
                return@launch
            }
            showBubble(window, bitmap)
        }
    }

    private fun showBubble(window: MemberWindow, bitmap: Bitmap) {
        val offset = PetOverlayGeometry.emoteOffset(bubbleOffsetIndex++)
        val bubble = PetOverlayGeometry.emoteBubbleWindow(
            petX = window.params.x,
            petY = window.params.y,
            petWidth = window.params.width,
            member = true,
            offsetX = offset.first,
            offsetY = offset.second,
            area = currentArea(),
        )
        val params = OverlayWindowSupport.overlayParams(
            size = PetOverlayGeometry.PixelSize(bubble.width, bubble.height),
            touchable = false,
            alpha = petOverlayConfig.opacity,
            title = OverlayWindowSupport.TITLE_ROOM_BUBBLE_PREFIX + window.uid,
        )
        params.x = bubble.x
        params.y = bubble.y
        val bubbleView = EmoteBubbleView(this)
        if (!addOverlayView(bubbleView, params)) return
        window.bubbleView = bubbleView
        window.bubbleParams = params
        bubbleView.play(bitmap, bubble.imageSize, bubble.rise)
        val runnable = Runnable {
            if (windows[window.uid] === window) removeBubble(window)
        }
        window.bubbleRunnable = runnable
        handler.postDelayed(runnable, BUBBLE_DURATION_MS)
    }

    private fun removeBubble(window: MemberWindow) {
        window.bubbleGeneration++
        window.bubbleJob?.cancel()
        window.bubbleJob = null
        window.bubbleRunnable?.let(handler::removeCallbacks)
        window.bubbleRunnable = null
        val bubble = window.bubbleView
        if (bubble != null) removeOverlayView(bubble)
        bubble?.clear()
        window.bubbleView = null
        window.bubbleParams = null
    }

    private fun removeBubbles() {
        windows.values.forEach(::removeBubble)
    }

    private fun detachMemberWindow(window: MemberWindow) {
        window.glide.cancel()
        removeBubble(window)
        window.drag = null
        if (window.attached) {
            removeOverlayView(window.view)
            window.attached = false
        }
        if (window.failed) {
            window.loadedKey = null
            window.failed = false
        }
    }

    private fun removeMemberWindow(window: MemberWindow) {
        detachMemberWindow(window)
        clearArtwork(window)
        window.view.setListener(null)
    }

    private fun removeAllWindows() {
        burnIn.setActive(false)
        burnInStep = 0
        layout.clear()
        if (windows.isEmpty()) return
        // Release map ownership before calling WindowManager, which may report another permission failure.
        val retiring = windows.values.toList()
        windows.clear()
        retiring.forEach(::removeMemberWindow)
    }

    /** A removed window and a superseded catalog both invalidate the pending sprite result. */
    private fun clearArtwork(window: MemberWindow) {
        window.loadJob?.cancel()
        window.loadJob = null
        window.loadGeneration++
        window.loadingKey = null
        window.loadedKey = null
        window.failed = false
        window.displayedRoleId = -1
        window.displayedAccessoryId = -1
        window.view.clearSprites()
    }

    /** Defer teardown when a platform failure occurs mid-iteration over the window map. */
    override fun permissionLost() = requestStop()

    private fun requestStop() {
        if (stopping) return
        stopping = true
        handler.post { close() }
    }

    /** Dragging, packing and bubble placement all use the same scaled edge gap. */
    private fun currentArea() = OverlayWindowSupport.usableArea(windowManager, density, petOverlayConfig.sizePercent)

    private inner class MemberWindow(
        val uid: Int,
        val view: PetView,
        val params: WindowManager.LayoutParams,
    ) : PetView.Listener {
        var attached = false
        var drag: PetDrag? = null
        val glide = WindowGlide()
        var baseStep = burnInStep
        var name = ""

        var loadJob: Job? = null
        var loadGeneration = 0
        var loadingKey: SpriteKey? = null
        var loadedKey: SpriteKey? = null
        var displayedRoleId = -1
        var displayedAccessoryId = -1
        var failed = false

        var bubbleJob: Job? = null
        var bubbleGeneration = 0
        var bubbleView: EmoteBubbleView? = null
        var bubbleParams: WindowManager.LayoutParams? = null
        var bubbleRunnable: Runnable? = null

        /** Only a failed local load can be retried; normal taps never impersonate a member. */
        override fun onPetTap() {
            if (!failed || !attached || stopping || windows[uid] !== this) return
            val key = loadedKey ?: return
            loadedKey = null
            ensureMemberArtwork(this, key)
        }

        override fun onDragStart(rawX: Float, rawY: Float) {
            if (!attached) return
            glide.cancel()
            drag = PetDrag(params.x, params.y, rawX, rawY, currentArea().landscape)
            removeBubble(this)
        }

        override fun onDragMove(rawX: Float, rawY: Float) {
            val gesture = drag ?: return
            if (!attached) return
            val area = currentArea()
            if (!OverlayWindowSupport.move(params, gesture, rawX, rawY, area)) return
            updateOverlayLayout(view, params)
        }

        override fun onDragEnd() {
            val gesture = drag ?: return
            drag = null
            baseStep = burnInStep
            if (!attached || stopping || windows[uid] !== this) return
            val room = currentState.roomNo ?: return
            if (room != container.roomManager.state.value.roomNo) return
            val area = currentArea()
            if (!gesture.belongsTo(area)) return updateVisibility()
            val position = MemberPosition(
                xFraction = PetOverlayGeometry.xFractionFor(params.x, area, params.width),
                yFraction = PetOverlayGeometry.yFractionFor(params.y, area, params.height),
            )
            memberPositions = memberPositions.withPosition(uid, position, area.landscape)
            updateVisibility()
            scope.launch {
                container.roomOverlayStore.setMemberPosition(uid, position, area.landscape)
            }
        }

        fun setName(member: RoomMember) {
            val display = member.nickname.ifBlank {
                getString(R.string.room_member_fallback, member.uid)
            }
            if (name == display) return
            name = display
            view.setLabel(display)
            view.contentDescription = getString(R.string.room_overlay_pet_description, display)
        }
    }

    private data class SpriteKey(
        val roleId: Int,
        val accessoryId: Int,
        val width: Int,
        val height: Int,
        val catalogFetchedAt: Long,
    )

    private companion object {
        const val BUBBLE_DURATION_MS = 1_000L
    }
}
