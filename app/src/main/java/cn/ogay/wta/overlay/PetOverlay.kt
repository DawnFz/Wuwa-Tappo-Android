package cn.ogay.wta.overlay

import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.os.SystemClock
import android.provider.Settings
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import androidx.core.content.ContextCompat
import cn.ogay.wta.R
import cn.ogay.wta.app.AppContainer
import cn.ogay.wta.app.MainActivity
import cn.ogay.wta.core.data.ChestRules
import cn.ogay.wta.core.data.OutfitRandomizer
import cn.ogay.wta.core.data.RestoreResult
import cn.ogay.wta.core.data.SessionState
import cn.ogay.wta.core.data.outfit
import cn.ogay.wta.core.model.ApiCodes
import cn.ogay.wta.core.model.AppearanceSelection
import cn.ogay.wta.core.model.CatalogIndex
import cn.ogay.wta.core.model.ChestPlace
import cn.ogay.wta.core.model.ChestReward
import cn.ogay.wta.core.model.PetInput
import cn.ogay.wta.core.model.PetOverlayConfig
import cn.ogay.wta.core.model.UserProfile
import cn.ogay.wta.core.network.ApiResult
import cn.ogay.wta.core.network.getOrNull
import cn.ogay.wta.feature.common.CollectionLabels
import cn.ogay.wta.input.TouchMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch

/** The visible desktop pet, its popup windows and the shared off-main-thread artwork cache. */
internal class PetOverlay(context: Context, container: AppContainer, onClosed: () -> Unit) :
    OverlayOwner(context, container, onClosed), PetView.Listener {
    private var initialized = false
    private var currentConfig = PetOverlayConfig()
    private val windowOpacity: Float get() = container.overlays.selfOpacity(currentConfig)
    private val rotation = PetRotation(scope, ::rotatePet)
    private val burnIn = BurnInTicker(scope, onStep = ::stepBurnIn)
    private val glide = WindowGlide()
    private var burnInStep = 0
    private var preview: AppearanceSelection? = null
    private var renderedOutfit: AppearanceSelection? = null

    private var currentProfile: UserProfile? = null
    private var currentIndex: CatalogIndex? = null
    private var catalogLoadFailed = false
    private var currentEmoteIds: List<Int> = emptyList()
    private var emoteBitmaps: Map<Int, Bitmap?> = emptyMap()
    private var loadedEmoteIds: List<Int>? = null
    private var loadingEmoteIds: List<Int>? = null
    private var emoteLoadJob: Job? = null
    private var emoteGeneration = 0

    private var surface: SelfPetSurface? = null
    private val petView: PetView? get() = surface?.pet
    private var petParams: WindowManager.LayoutParams? = null
    private var petAttached = false
    private var menuView: EmoteMenuView? = null
    private var menuParams: WindowManager.LayoutParams? = null
    private var bubbleView: EmoteBubbleView? = null
    private var bubbleParams: WindowManager.LayoutParams? = null
    private var bubbleOffsetIndex = 0
    private var bubbleLoadJob: Job? = null
    private var chestTickJob: Job? = null
    private var chestTickMode = ChestTickMode.NONE
    private var hasReadyChestVisible = false
    private var chestOpenJob: Job? = null
    private var chestBarVisible = false
    private var chestRewardView: ChestRewardBubbleView? = null
    private var chestRewardParams: WindowManager.LayoutParams? = null
    private var chestRewardLoadJob: Job? = null
    private val roomEmotes = RoomEmoteGate()

    private var drag: PetDrag? = null

    private var spriteGeneration = 0
    private var spriteLoadJob: Job? = null
    private var loadingSpriteKey: SpriteKey? = null
    private var loadedSpriteKey: SpriteKey? = null
    private var displayedCharacterId = -1
    private var displayedAccessoryId = -1
    private var spriteLoadFailed = false

    private val emoteSelected: (Int) -> Unit = { id -> onEmoteSelected(id) }
    private val bubbleHideRunnable = Runnable { removeBubble() }
    private val chestRewardHideRunnable = Runnable { removeChestReward() }

    /** Alignment depends on the display configuration even when the activity is in the background. */
    override fun onConfigurationChanged(newConfig: Configuration) {
        if (!initialized || stopping) return
        // A queued UP from the old display must not overwrite the other orientation.
        glide.cancel()
        burnIn.setActive(false)
        burnInStep = 0
        drag = null
        closePopups()
        updateVisibility()
    }

    /** Drop all artwork and callback references on a user stop or a lost session. */
    override fun releaseWindows() {
        glide.cancel()
        burnIn.setActive(false)
        burnInStep = 0
        stopChestTick()
        chestOpenJob?.cancel()
        chestOpenJob = null
        chestBarVisible = false
        closePopups()
        detachPetWindow()
        petView?.clearSprites()
        petView?.setListener(null)
        surface = null
        petParams = null
        emoteBitmaps = emptyMap()
        currentProfile = null
        currentIndex = null
    }

    // region PetView.Listener

    /** A physical touch already has a down-edge animation while global counting is active. */
    override fun animatesFingerDown(): Boolean = container.clicks.state.value.countsTouchesFor(currentProfile?.id)

    override fun onPetTap() {
        if (!initialized || stopping || !petAttached || currentConfig.clickThrough) return
        container.roomManager.sendTap()
        if (currentIndex == null) {
            if (catalogLoadFailed) retryCatalog()
            return
        }
        if (spriteLoadFailed) {
            spriteLoadFailed = false
            petView?.setStatus(getString(R.string.overlay_status_loading))
            ensureSpritesLoaded(force = true)
            return
        }
        if (menuView != null) {
            closeEmoteMenu(animated = true)
        } else if (currentEmoteIds.isEmpty()) {
            Toast.makeText(this, R.string.settings_no_emotes, Toast.LENGTH_SHORT).show()
        } else {
            if (!animatesFingerDown()) removeBubble()
            openEmoteMenu()
        }
        randomEmote(PetInput.PET)
    }

    override fun onSettingsTap() {
        startActivity(
            Intent(this, MainActivity::class.java)
                .addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP,
                )
                .putExtra(MainActivity.EXTRA_OPEN_SETTINGS, true),
        )
    }

    override fun onChestTap(place: ChestPlace) {
        if (!initialized || stopping || !petAttached || currentConfig.clickThrough) return
        if (chestOpenJob?.isActive == true) return
        chestOpenJob = scope.launch {
            try {
                when (val result = container.chestRepository.openChest(place)) {
                    is ApiResult.Success -> {
                        if (!stopping && petAttached && overlayAllowed && !container.petWindows.hidden.value) {
                            showChestReward(result.value)
                        }
                    }

                    is ApiResult.Failure -> {
                        if (!stopping) {
                            val message = if (
                                result.error.code == ApiCodes.CHEST_UNAVAILABLE ||
                                result.error.code == ApiCodes.CHEST_COOLDOWN
                            ) {
                                getString(R.string.chest_overlay_synced)
                            } else {
                                ChestRules.formatError(result.error)
                            }
                            Toast.makeText(this@PetOverlay, message, Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            } finally {
                chestOpenJob = null
                refreshChestBadges()
            }
        }
    }

    override fun onDragStart(rawX: Float, rawY: Float) {
        val params = petParams ?: return
        if (!petAttached || currentConfig.clickThrough) return
        glide.cancel()
        drag = PetDrag(params.x, params.y, rawX, rawY, currentArea().landscape)
        closePopups()
    }

    override fun onDragMove(rawX: Float, rawY: Float) {
        val params = petParams ?: return
        val gesture = drag ?: return
        if (!petAttached || !OverlayWindowSupport.move(params, gesture, rawX, rawY, currentArea())) return
        updateOverlayLayout(surface ?: return, params)
    }

    override fun onDragEnd() {
        val gesture = drag ?: return
        drag = null
        burnInStep = 0
        val params = petParams ?: return
        val area = currentArea()
        if (!gesture.belongsTo(area)) return updateVisibility()
        publishSelfBounds(PetOverlayGeometry.PixelPoint(params.x, params.y), PetOverlayGeometry.PixelSize(params.width, params.height))
        val xFraction = PetOverlayGeometry.xFractionFor(params.x, area, params.width)
        val yFraction = PetOverlayGeometry.yFractionFor(params.y, area, params.height)
        currentConfig = currentConfig.withPosition(xFraction, yFraction, area.landscape)
        scope.launch {
            container.petOverlayStore.setPosition(xFraction, yFraction, area.landscape)
        }
    }

    // endregion

    /** Each new owner verifies the saved setting and the current session only once. */
    override fun start() {
        scope.launch {
            try {
                initialize()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                requestStop(disableSetting = false)
            }
        }
    }

    private suspend fun initialize() {
        if (!Settings.canDrawOverlays(this)) {
            requestStop(disableSetting = true)
            return
        }
        if (!container.petOverlayStore.config.first().enabled) {
            requestStop(disableSetting = false)
            return
        }
        val session = container.sessionManager
        if (session.state.value is SessionState.SignedOut) {
            requestStop(disableSetting = true)
            return
        }
        if (session.profile.value == null) {
            when (val restored = session.restore()) {
                is RestoreResult.Restored -> Unit
                is RestoreResult.Failed -> {
                    if (restored.error.isAuthFailure) {
                        requestStop(disableSetting = true)
                    } else {
                        requestStop(disableSetting = false)
                    }
                    return
                }

                RestoreResult.NoSession -> {
                    requestStop(disableSetting = true)
                    return
                }
            }
        }
        val profile = session.profile.value
        if (profile == null) {
            requestStop(disableSetting = false)
            return
        }
        container.catalogRepository.ensureLoaded()
        if (stopping) return
        currentProfile = profile
        currentIndex = container.catalogRepository.index.value
        catalogLoadFailed = currentIndex == null
        initialized = true
        startCollectors()
    }

    private fun startCollectors() {
        scope.launch {
            container.petOverlayStore.config.collectLatest(::onConfig)
        }
        scope.launch {
            container.petWindows.hidden.collect {
                updateVisibility()
            }
        }
        scope.launch {
            container.sessionManager.profile.collect(::onProfile)
        }
        scope.launch {
            container.clicks.state.collect {
                if (!petAttached) return@collect
                petView?.setClickText(clickCountLabel(currentProfile))
                refreshChestBadges()
                if (watchOutside != (petView?.windowTouches != null)) updatePetWindowGeometry()
            }
        }
        scope.launch {
            merge(
                container.serverClock.synced,
                container.chestRepository.openingPlace,
                container.chestRepository.clockSyncing,
                container.chestRepository.stateVersion,
            ).collect {
                refreshChestBadges()
            }
        }
        scope.launch {
            container.autoChestOpener.rewards.collect { reward ->
                if (!stopping && petAttached && overlayAllowed && !container.petWindows.hidden.value) {
                    showChestReward(reward)
                }
            }
        }
        scope.launch {
            container.clicks.touches.collect { owner ->
                if (stopping || !petAttached || !overlayAllowed || container.petWindows.hidden.value) return@collect
                if (owner != container.sessionManager.clickOwner() || !animatesFingerDown()) return@collect
                // A physical down must not open the menu or synthesize a room tap.
                petView?.tap()
                randomEmote(PetInput.SCREEN)
            }
        }
        scope.launch {
            container.sessionManager.state.collect { state ->
                if (state is SessionState.SignedOut) {
                    requestStop(disableSetting = true)
                }
            }
        }
        scope.launch {
            container.catalogRepository.index.collect(::onCatalog)
        }
    }

    private fun onConfig(incoming: PetOverlayConfig) {
        val config = incoming.sanitized()
        val previous = currentConfig
        currentConfig = config
        if (!initialized) return
        if (!config.enabled) {
            requestStop(disableSetting = false)
            return
        }
        if (config.clickThrough != previous.clickThrough) drag = null
        val anchorChanged =
            config.xFraction != previous.xFraction ||
                config.yFraction != previous.yFraction ||
                config.landscapeXFraction != previous.landscapeXFraction ||
                config.landscapeYFraction != previous.landscapeYFraction
        if (config.burnInShift != previous.burnInShift || anchorChanged) {
            glide.cancel()
            burnInStep = 0
        }
        val closePopupsNeeded =
            config.clickThrough != previous.clickThrough ||
                config.sizePercent != previous.sizePercent ||
                anchorChanged
        if (closePopupsNeeded) closePopups()
        updateVisibility()
        refreshChestBadges()
    }

    /** Server state is authoritative; a preview never modifies it or writes to the room. */
    private fun onProfile(profile: UserProfile?) {
        currentProfile = profile
        petView?.setLabel(profile?.displayName.orEmpty())
        petView?.setClickText(clickCountLabel(profile))
        refreshChestBadges()
        if (initialized && !stopping) updateVisibility()
    }

    /** A local tick can only draw from the active account's last successful inventory. */
    private fun rotatePet(key: RotationKey) {
        val profile = container.sessionManager.profile.value ?: return
        if (!petAttached || !shouldShowOverlay() || key.accountId != profile.id || key.source != profile.outfit()) return
        val index = currentIndex ?: return
        val inventory = container.collectionRepository.state.value
        if (!OutfitRandomizer.ready(inventory, key.accountId)) return
        val source = preview?.copy(emoteAssetIds = key.source.emoteAssetIds) ?: key.source
        preview = OutfitRandomizer.pick(
            inventory.bags, index, source = source, mode = key.mode, keepEmotes = true,
        ) ?: return
        updateVisibility()
    }

    /** Reset local artwork on an account, outfit or mode change; never reset for a position update. */
    private fun syncOutfit() {
        val profile = currentProfile ?: return
        val source = profile.outfit()
        val key = RotationKey.active(currentConfig, petAttached, profile.id, source)
        if (rotation.update(key)) preview = null
        val outfit = preview ?: source
        if (renderedOutfit == outfit) return
        renderedOutfit = outfit
        closePopups()
        val ids = outfit.emoteAssetIds.take(5)
        if (ids == currentEmoteIds) return
        currentEmoteIds = ids
        resetEmotes()
    }

    /** Invalidate both in-flight menu loads and late bubble callbacks. */
    private fun resetEmotes() {
        emoteLoadJob?.cancel()
        emoteGeneration++
        loadingEmoteIds = null
        loadedEmoteIds = null
        emoteBitmaps = emptyMap()
    }

    /** A published index is complete and shared with the account and every other window. */
    private fun onCatalog(index: CatalogIndex?) {
        if (index == null || currentIndex === index || stopping) return
        currentIndex = index
        catalogLoadFailed = false
        if (!initialized) return
        spriteLoadJob?.cancel()
        spriteGeneration++
        loadingSpriteKey = null
        loadedSpriteKey = null
        spriteLoadFailed = false
        resetEmotes()
        preview = null
        if (!petAttached) return
        syncOutfit()
        closePopups()
        ensureSpritesLoaded(force = true)
        ensureEmotesLoaded(force = true)
    }

    /** Keep the self window and popups in sync with permission, lock and visibility. */
    override fun updateVisibility() {
        if (!shouldShowOverlay()) {
            burnIn.setActive(false)
            stopChestTick()
            closePopups()
            detachPetWindow()
            return
        }
        val wasAttached = petAttached
        attachPetWindowIfNeeded()
        if (!petAttached) {
            burnIn.setActive(false)
            stopChestTick()
            return
        }
        if (!wasAttached && container.sessionManager.nextSilentSyncDelayMs() <= 0L) {
            scope.launch { container.sessionManager.syncProfileSilently() }
        }
        if (!container.serverClock.synced.value) {
            scope.launch {
                container.chestRepository.ensureClockSynced()
                refreshChestBadges()
            }
        }
        syncOutfit()
        updatePetWindowGeometry()
        updatePopupOpacity()
        ensureSpritesLoaded()
        ensureEmotesLoaded()
        refreshChestBadges()
        burnIn.setActive(currentConfig.burnInShift)
    }

    private fun shouldShowOverlay(): Boolean =
        initialized &&
            currentConfig.enabled &&
            !container.petWindows.hidden.value &&
            overlayAllowed &&
            currentProfile != null &&
            !stopping &&
            Settings.canDrawOverlays(this)

    /** Only an opted-in, touchable self window may request outside-down notifications. */
    private val watchOutside: Boolean
        get() {
            val status = container.clicks.state.value
            return !currentConfig.clickThrough && status.mode == TouchMode.WINDOW && status.uid == currentProfile?.id
        }

    /** Preserve the logical pet anchor while adding space above a non-touchable window. */
    private fun currentFrame(): PetOverlayGeometry.SelfWindow {
        val area = currentArea()
        val size = PetOverlayGeometry.selfSize(currentConfig, density, chestBarVisible)
        val gesture = drag?.takeIf { it.belongsTo(area) }
        drag = gesture
        val baseAnchor = gesture?.let { PetOverlayGeometry.PixelPoint(it.x, it.y) }
            ?: PetOverlayGeometry.position(currentConfig, area, size)
        val shiftedAnchor = if (gesture == null && currentConfig.burnInShift) {
            BurnInShift.pointFor(baseAnchor, area, size, density, burnInStep)
        } else {
            baseAnchor
        }
        return PetOverlayGeometry.selfWindow(shiftedAnchor, size, area, currentConfig.clickThrough)
    }

    private fun stepBurnIn() {
        if (stopping || !petAttached || !currentConfig.burnInShift || drag != null ||
            menuView != null || bubbleView != null || chestRewardView != null
        ) {
            return
        }
        val params = petParams ?: return
        val root = surface ?: return
        burnInStep++
        val frame = currentFrame()
        if (params.width != frame.size.width || params.height != frame.size.height || root.headroom != frame.headroom) {
            updatePetWindowGeometry()
            return
        }
        glide.glideTo(params.x, params.y, frame.x, frame.y) { x, y ->
            if (!stopping && petAttached && drag == null && petParams === params) {
                params.x = x
                params.y = y
                updateOverlayLayout(root, params)
            }
        }
    }

    /** The root owns the platform window; the pet child always keeps the original artwork size. */
    private fun attachPetWindowIfNeeded() {
        if (petAttached || !shouldShowOverlay()) return
        val root = surface ?: SelfPetSurface(this).also {
            it.pet.setListener(this)
            it.pet.contentDescription = getString(R.string.overlay_pet_description)
            surface = it
        }
        root.pet.setLabel(currentProfile?.displayName.orEmpty())
        root.pet.setClickText(clickCountLabel(currentProfile))
        refreshPlaceholderStatus(root.pet)
        val frame = currentFrame()
        val params = overlayWindowParams(
            size = frame.size,
            touchable = !currentConfig.clickThrough,
            title = OverlayWindowSupport.TITLE_PET,
            watchOutside = watchOutside,
        )
        root.headroom = frame.headroom
        params.x = frame.x
        params.y = frame.y
        if (!addOverlayView(root, params)) return
        petParams = params
        petAttached = true
    }

    private fun detachPetWindow() {
        glide.cancel()
        burnIn.setActive(false)
        stopChestTick()
        burnInStep = 0
        chestBarVisible = false
        val root = surface
        root?.pet?.windowTouches = null
        root?.pet?.setChestSlots(null, null)
        if (petAttached && root != null) removeOverlayView(root)
        rotation.update(null)
        preview = null
        petAttached = false
        drag = null
        petParams = null
        container.petWindows.setSelfBounds(null)
    }

    /** Geometry changes on drag, rotation or configuration, not on emote start, replacement or end. */
    private fun updatePetWindowGeometry() {
        val params = petParams ?: return
        val root = surface ?: return
        if (!petAttached) return
        glide.cancel()
        val frame = currentFrame()
        val watch = watchOutside
        val flags = overlayFlags(touchable = !currentConfig.clickThrough, watchOutside = watch)
        val alpha = windowOpacity
        root.headroom = frame.headroom
        if (params.width != frame.size.width || params.height != frame.size.height ||
            params.x != frame.x || params.y != frame.y || params.flags != flags || params.alpha != alpha
        ) {
            params.width = frame.size.width
            params.height = frame.size.height
            params.x = frame.x
            params.y = frame.y
            params.flags = flags
            params.alpha = alpha
            updateOverlayLayout(root, params)
        }
        root.pet.windowTouches = container.windowTouches.takeIf { petAttached && watch && !stopping }
        if (petAttached && drag == null) {
            val area = currentArea()
            val size = PetOverlayGeometry.selfSize(currentConfig, density, chestBarVisible)
            publishSelfBounds(PetOverlayGeometry.position(currentConfig, area, size), size)
        }
    }

    /** Member layout avoids the unshifted pet anchor so burn-in ticks never trigger member repacking. */
    private fun publishSelfBounds(anchor: PetOverlayGeometry.PixelPoint, size: PetOverlayGeometry.PixelSize) {
        container.petWindows.setSelfBounds(
            PetOverlayGeometry.PixelArea(anchor.x, anchor.y, anchor.x + size.width, anchor.y + size.height),
        )
    }

    private fun updatePopupOpacity() {
        val alpha = windowOpacity
        val menu = menuView
        val menuLayout = menuParams
        if (menu != null && menuLayout != null && menuLayout.alpha != alpha) {
            menuLayout.alpha = alpha
            updateOverlayLayout(menu, menuLayout)
        }
        val bubble = bubbleView
        val bubbleLayout = bubbleParams
        if (bubble != null && bubbleLayout != null && bubbleLayout.alpha != alpha) {
            bubbleLayout.alpha = alpha
            updateOverlayLayout(bubble, bubbleLayout)
        }
        val reward = chestRewardView
        val rewardLayout = chestRewardParams
        if (reward != null && rewardLayout != null && rewardLayout.alpha != alpha) {
            rewardLayout.alpha = alpha
            updateOverlayLayout(reward, rewardLayout)
        }
    }

    private fun ensureSpritesLoaded(force: Boolean = false) {
        if (!petAttached) return
        val outfit = renderedOutfit ?: return
        val index = currentIndex
        if (index == null) {
            petView?.setStatus(
                getString(
                    if (catalogLoadFailed) {
                        R.string.overlay_status_error
                    } else {
                        R.string.overlay_status_loading
                    },
                ),
            )
            return
        }
        val characterId = outfit.characterAssetId
        val accessoryId = outfit.accessoryAssetId
        val size = PetOverlayGeometry.petSize(currentConfig, density)
        val key = SpriteKey(
            characterId = characterId,
            accessoryId = accessoryId,
            width = size.width,
            height = size.height,
            catalogFetchedAt = index.catalog.fetchedAtEpochMs,
        )
        if (!force && (loadingSpriteKey == key || loadedSpriteKey == key)) return

        spriteLoadJob?.cancel()
        spriteGeneration++
        val view = petView ?: return
        if (displayedCharacterId != characterId || displayedAccessoryId != accessoryId) {
            view.clearSprites()
            displayedCharacterId = -1
            displayedAccessoryId = -1
        }
        spriteLoadFailed = false
        loadingSpriteKey = key
        view.setStatus(getString(R.string.overlay_status_loading))
        val requestSize = size
        val generation = spriteGeneration
        spriteLoadJob = scope.launch {
            val artwork = PetArtworkLoader.load(
                index = index,
                imageStore = container.imageStore,
                onMissingAsset = container.catalogRepository::onMissingAsset,
                characterId = characterId,
                accessoryId = accessoryId,
                width = requestSize.width,
            )
            if (generation != spriteGeneration || stopping) return@launch
            loadingSpriteKey = null
            if (artwork == null) {
                displayedCharacterId = -1
                displayedAccessoryId = -1
                view.clearSprites()
                view.setStatus(getString(R.string.overlay_status_error), isError = true)
                spriteLoadFailed = true
                loadedSpriteKey = key
            } else {
                displayedCharacterId = characterId
                displayedAccessoryId = accessoryId
                view.setSprites(artwork)
                view.setStatus("")
                spriteLoadFailed = false
                loadedSpriteKey = key
            }
        }
    }

    private fun ensureEmotesLoaded(force: Boolean = false) {
        if (!petAttached) return
        val ids = currentEmoteIds
        val index = currentIndex ?: return
        if (!force && (loadingEmoteIds == ids || loadedEmoteIds == ids)) return
        emoteLoadJob?.cancel()
        emoteGeneration++
        val generation = emoteGeneration
        loadingEmoteIds = ids
        val target = emoteTargetSize()
        emoteLoadJob = scope.launch {
            val result = LinkedHashMap<Int, Bitmap?>()
            for (id in ids) {
                val url = index.emote(id)?.image?.url
                result[id] = url?.let { container.imageStore.load(it, target, target) }
            }
            if (generation != emoteGeneration || stopping) return@launch
            emoteBitmaps = result
            loadedEmoteIds = ids
            loadingEmoteIds = null
            refreshOpenMenu()
        }
    }

    private fun refreshOpenMenu() {
        val menu = menuView ?: return
        val ids = currentEmoteIds
        menu.bind(ids, ids.map { emoteBitmaps[it] }, emoteSelected)
    }

    private fun refreshPlaceholderStatus(view: PetView) {
        when {
            currentIndex == null -> view.setStatus(
                getString(
                    if (catalogLoadFailed) {
                        R.string.overlay_status_error
                    } else {
                        R.string.overlay_status_loading
                    },
                ),
            )

            spriteLoadFailed -> view.setStatus(getString(R.string.overlay_status_error))
            displayedCharacterId > 0 -> view.setStatus("")
            loadingSpriteKey != null -> view.setStatus(getString(R.string.overlay_status_loading))
        }
    }

    private fun retryCatalog() {
        catalogLoadFailed = false
        petView?.setStatus(getString(R.string.overlay_status_loading))
        scope.launch {
            // Successful loads are applied once by the catalog collector.
            if (container.catalogRepository.ensureLoaded().getOrNull() == null) {
                catalogLoadFailed = true
                petView?.setStatus(getString(R.string.overlay_status_error))
            }
        }
    }

    private fun openEmoteMenu() {
        if (menuView != null || petParams == null || !petAttached) return
        glide.cancel()
        val ids = currentEmoteIds
        if (ids.isEmpty()) return
        val bitmaps = ids.map { emoteBitmaps[it] }
        val pet = petParams ?: return
        val size = PetOverlayGeometry.emoteMenuSize(pet.width)
        val params = overlayWindowParams(
            size = size,
            touchable = true,
            title = OverlayWindowSupport.TITLE_MENU,
            watchOutside = false,
        )
        val position = PetOverlayGeometry.emoteMenuPosition(
            petX = pet.x,
            petY = pet.y,
            petWidth = pet.width,
            menuWidth = size.width,
            menuHeight = size.height,
            area = currentArea(),
        )
        params.x = position.x
        params.y = position.y
        val menu = EmoteMenuView(this).also {
            it.bind(ids, bitmaps, emoteSelected)
            it.contentDescription = getString(R.string.overlay_menu_description)
        }
        if (!addOverlayView(menu, params)) return
        menuView = menu
        menuParams = params
        if (loadingEmoteIds != ids) {
            ensureEmotesLoaded()
        }
    }

    private fun closeEmoteMenu(animated: Boolean = false) {
        val view = menuView ?: return
        if (!animated) {
            removeOverlayView(view)
            view.clear()
            menuView = null
            menuParams = null
            return
        }
        view.close {
            if (menuView === view) {
                removeOverlayView(view)
                view.clear()
                menuView = null
                menuParams = null
            }
        }
    }

    /** Automatic feedback and explicit menu selections share the same equipment and room checks. */
    private fun randomEmote(source: PetInput) {
        val id = currentConfig.tapEmote(currentEmoteIds, source = source, counting = animatesFingerDown()) ?: return
        onEmoteSelected(id, automatic = true)
    }

    /** A real screen contact can trigger a visible pass-through pet; a manual menu selection cannot. */
    private fun onEmoteSelected(emoteId: Int, automatic: Boolean = false) {
        if (!initialized || stopping || !petAttached || !overlayAllowed || container.petWindows.hidden.value) return
        if (!automatic && currentConfig.clickThrough) return
        if (emoteId !in currentEmoteIds || currentProfile?.emote?.none { it.id == emoteId } != false) return
        if (roomEmotes.allow(SystemClock.elapsedRealtime(), automatic)) container.roomManager.sendEmotion(emoteId)
        bubbleLoadJob?.cancel()
        val cached = emoteBitmaps[emoteId]
        if (cached != null) {
            showEmoteBubble(cached)
            return
        }
        val url = currentIndex?.emote(emoteId)?.image?.url ?: return
        val generation = emoteGeneration
        bubbleLoadJob = scope.launch {
            val target = emoteTargetSize()
            val loaded = container.imageStore.load(url, target, target) ?: return@launch
            if (stopping || !petAttached || !overlayAllowed || container.petWindows.hidden.value) return@launch
            if (generation != emoteGeneration || emoteId !in currentEmoteIds) return@launch
            emoteBitmaps = emoteBitmaps + (emoteId to loaded)
            showEmoteBubble(loaded)
        }
    }

    /** A pass-through bubble is an ordinary child, never a second obscuring system window. */
    private fun showEmoteBubble(bitmap: Bitmap) {
        if (!petAttached || stopping) return
        val pet = petParams ?: return
        val root = surface ?: return
        val offset = PetOverlayGeometry.emoteOffset(bubbleOffsetIndex++)
        val bubble = PetOverlayGeometry.emoteBubbleWindow(
            petX = pet.x,
            petY = pet.y + root.headroom,
            petWidth = pet.width,
            member = false,
            offsetX = offset.first,
            offsetY = offset.second,
            area = currentArea(),
        )
        val view = bubbleView ?: EmoteBubbleView(this)
        if (currentConfig.clickThrough) {
            if (bubbleParams != null) {
                removeOverlayView(view)
                bubbleParams = null
            }
            root.placeBubble(view, bubble, pet)
        } else {
            if (view.parent === root) root.removeView(view)
            val params = placeFloatingWindow(view, bubble, bubbleParams, OverlayWindowSupport.TITLE_BUBBLE) ?: return
            bubbleParams = params
        }
        bubbleView = view
        view.play(bitmap, bubble.imageSize, bubble.rise)
        handler.removeCallbacks(bubbleHideRunnable)
        handler.postDelayed(bubbleHideRunnable, BUBBLE_DURATION_MS)
    }

    /** A touchable pet keeps its small hit area, with floating bubbles in separate non-touchable windows. */
    private fun placeFloatingWindow(
        view: View,
        bubble: PetOverlayGeometry.EmoteBubbleWindow,
        existingParams: WindowManager.LayoutParams?,
        title: String,
    ): WindowManager.LayoutParams? {
        val params = existingParams ?: overlayWindowParams(
            size = PetOverlayGeometry.PixelSize(bubble.width, bubble.height),
            touchable = false,
            title = title,
        )
        params.x = bubble.x
        params.y = bubble.y
        params.width = bubble.width
        params.height = bubble.height
        if (existingParams == null) {
            if (!addOverlayView(view, params)) return null
        } else {
            updateOverlayLayout(view, params)
        }
        return if (stopping) null else params
    }

    /** Use the actual attachment, not a preference which may already have switched modes. */
    private fun removeBubble() {
        handler.removeCallbacks(bubbleHideRunnable)
        val view = bubbleView ?: return
        view.clear()
        if (bubbleParams == null) surface?.removeView(view) else removeOverlayView(view)
        bubbleView = null
        bubbleParams = null
    }

    private fun closePopups() {
        bubbleLoadJob?.cancel()
        bubbleLoadJob = null
        closeEmoteMenu()
        removeBubble()
        removeChestReward()
    }

    private fun refreshChestBadges() {
        val view = petView ?: return
        if (!petAttached || stopping || !overlayAllowed || container.petWindows.hidden.value) {
            view.setChestSlots(null, null)
            stopChestTick()
            if (chestBarVisible) {
                chestBarVisible = false
                if (petAttached) updatePetWindowGeometry()
            }
            return
        }
        val state = container.chestRepository.snapshot()
        val (showLeft, showRight) = ChestRules.overlayVisibility(
            left = state.left,
            right = state.right,
            availableClicks = state.availableClicks,
            clockReady = state.clockReady,
            alwaysShowChest = currentConfig.alwaysShowChest,
        )
        val nextVisible = showLeft || showRight
        if (nextVisible != chestBarVisible) {
            chestBarVisible = nextVisible
            updatePetWindowGeometry()
        }
        view.setChestSlots(
            left = PetChestSlotUi(
                place = ChestPlace.LEFT,
                visible = showLeft,
                ready = state.left.ready,
                opening = state.left.opening,
                countdownText = state.left.countdownText,
                progress = state.left.progress,
            ),
            right = PetChestSlotUi(
                place = ChestPlace.RIGHT,
                visible = showRight,
                ready = state.right.ready,
                opening = state.right.opening,
                countdownText = state.right.countdownText,
                progress = state.right.progress,
            ),
        )
        val needsCountdownTick = (showLeft && state.left.remainingMs > 0L) || (showRight && state.right.remainingMs > 0L)
        val hasReadyChest = (showLeft && state.left.ready) || (showRight && state.right.ready)
        hasReadyChestVisible = hasReadyChest
        val nextMode = when {
            needsCountdownTick -> ChestTickMode.COUNTDOWN
            hasReadyChest -> ChestTickMode.READY_SYNC
            else -> ChestTickMode.NONE
        }
        updateChestTick(nextMode)
    }

    private fun updateChestTick(mode: ChestTickMode) {
        if (mode == ChestTickMode.NONE) {
            stopChestTick()
            return
        }
        if (mode == chestTickMode && chestTickJob?.isActive == true) return
        stopChestTick()
        chestTickMode = mode
        chestTickJob = scope.launch {
            when (mode) {
                ChestTickMode.COUNTDOWN -> {
                    while (!stopping && petAttached && overlayAllowed && !container.petWindows.hidden.value) {
                        delay(1_000L)
                        if (hasReadyChestVisible && container.sessionManager.nextSilentSyncDelayMs() <= 0L) {
                            scope.launch { container.sessionManager.syncProfileSilently() }
                        }
                        refreshChestBadges()
                    }
                }

                ChestTickMode.READY_SYNC -> {
                    while (!stopping && petAttached && overlayAllowed && !container.petWindows.hidden.value) {
                        val waitMs = container.sessionManager.nextSilentSyncDelayMs().coerceAtLeast(1_000L)
                        delay(waitMs)
                        if (stopping || !petAttached || !overlayAllowed || container.petWindows.hidden.value) break
                        if (container.sessionManager.nextSilentSyncDelayMs() <= 0L) {
                            container.sessionManager.syncProfileSilently()
                        }
                        refreshChestBadges()
                    }
                }

                ChestTickMode.NONE -> Unit
            }
        }
    }

    private fun stopChestTick() {
        chestTickJob?.cancel()
        chestTickJob = null
        chestTickMode = ChestTickMode.NONE
        hasReadyChestVisible = false
    }

    private fun showChestReward(reward: ChestReward) {
        chestRewardLoadJob?.cancel()
        val url = reward.imageUrl
        if (url.isNullOrBlank()) {
            presentChestReward(reward, null)
            return
        }
        chestRewardLoadJob = scope.launch {
            val petWidth = petParams?.width ?: PetOverlayGeometry.petSize(currentConfig, density).width
            val target = PetOverlayGeometry.chestRewardImageSize(petWidth)
            val loaded = container.imageStore.load(url, target, target)
            if (stopping || !petAttached || !overlayAllowed || container.petWindows.hidden.value) return@launch
            presentChestReward(reward, loaded)
        }
    }

    private fun presentChestReward(reward: ChestReward, bitmap: Bitmap?) {
        if (!petAttached || stopping) return
        val pet = petParams ?: return
        val root = surface ?: return
        val bubble = PetOverlayGeometry.chestRewardBubbleWindow(
            petX = pet.x,
            petY = pet.y + root.headroom,
            petWidth = pet.width,
            place = reward.place,
            area = currentArea(),
        )
        val view = chestRewardView ?: ChestRewardBubbleView(this)
        if (currentConfig.clickThrough) {
            if (chestRewardParams != null) {
                removeOverlayView(view)
                chestRewardParams = null
            }
            root.placeBubble(view, bubble, pet)
        } else {
            if (view.parent === root) root.removeView(view)
            val params = placeFloatingWindow(view, bubble, chestRewardParams, OverlayWindowSupport.TITLE_CHEST_REWARD)
                ?: return
            chestRewardParams = params
        }
        chestRewardView = view
        val rarityColor = ContextCompat.getColor(this, CollectionLabels.rarityColorRes(reward.rarity))
        view.play(
            bitmap = bitmap,
            tileSize = bubble.imageSize,
            rise = bubble.rise,
            rarityColor = rarityColor,
            showNewTag = reward.isDuplicate == false,
            newLabel = getString(R.string.chest_reward_new_short),
        )
        handler.removeCallbacks(chestRewardHideRunnable)
        handler.postDelayed(chestRewardHideRunnable, ChestRewardBubbleView.DURATION_MS + 60L)
    }

    private fun removeChestReward() {
        handler.removeCallbacks(chestRewardHideRunnable)
        chestRewardLoadJob?.cancel()
        chestRewardLoadJob = null
        val view = chestRewardView ?: return
        view.clear()
        if (chestRewardParams == null) surface?.removeView(view) else removeOverlayView(view)
        chestRewardView = null
        chestRewardParams = null
    }

    /** Project pending local contacts without refreshing sprites, menus or room membership. */
    private fun clickCountLabel(profile: UserProfile?): String =
        (profile?.let(container.clicks.state.value::balance) ?: 0L).toString()

    private fun emoteTargetSize(): Int {
        val width = petParams?.width ?: PetOverlayGeometry.petSize(currentConfig, density).width
        return PetOverlayGeometry.emoteBubbleImageSize(width, member = false)
    }

    private fun currentArea(): PetOverlayGeometry.PixelArea =
        OverlayWindowSupport.usableArea(windowManager, density, currentConfig.sizePercent)

    private fun overlayFlags(touchable: Boolean, watchOutside: Boolean = false): Int =
        OverlayWindowSupport.windowFlags(touchable, watchOutside)

    private fun overlayWindowParams(
        size: PetOverlayGeometry.PixelSize,
        touchable: Boolean,
        title: String,
        watchOutside: Boolean = false,
    ): WindowManager.LayoutParams = OverlayWindowSupport.overlayParams(
        size = size,
        touchable = touchable,
        alpha = windowOpacity,
        title = title,
        watchOutside = watchOutside,
    )

    /** A revoked overlay permission also disables future attempts to show the self pet. */
    override fun permissionLost() = requestStop(disableSetting = true)

    private fun requestStop(disableSetting: Boolean) {
        if (stopping) return
        stopping = true
        initialized = false
        if (!disableSetting) return close()
        closePopups()
        detachPetWindow()
        scope.launch {
            try {
                container.petOverlayStore.setEnabled(false)
            } catch (_: Exception) {
                // The window must close even if the preference write fails.
            }
            close()
        }
    }

    private enum class ChestTickMode {
        NONE,
        COUNTDOWN,
        READY_SYNC,
    }

    private data class SpriteKey(
        val characterId: Int,
        val accessoryId: Int,
        val width: Int,
        val height: Int,
        val catalogFetchedAt: Long,
    )

    private companion object {
        const val BUBBLE_DURATION_MS = 1_000L
    }
}
