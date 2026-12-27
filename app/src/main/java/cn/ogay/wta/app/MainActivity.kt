package cn.ogay.wta.app

import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.drawable.StateListDrawable
import android.os.Bundle
import android.provider.Settings
import android.util.StateSet
import android.view.View
import android.widget.TextView
import androidx.activity.OnBackPressedDispatcherOwner
import androidx.activity.addCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.toDrawable
import androidx.core.net.toUri
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import cn.ogay.wta.R
import cn.ogay.wta.core.data.AppUpdateInfo
import cn.ogay.wta.core.data.InitializationState
import cn.ogay.wta.core.data.RoomManagementFeedback
import cn.ogay.wta.core.data.SessionState
import cn.ogay.wta.core.ui.PaperBackgroundDrawable
import cn.ogay.wta.core.ui.bundledArt
import cn.ogay.wta.databinding.ActivityMainBinding
import cn.ogay.wta.feature.atlas.AtlasPageController
import cn.ogay.wta.feature.bag.BagPageController
import cn.ogay.wta.feature.common.AppUpdateDialog
import cn.ogay.wta.feature.common.ChestRewardDialog
import cn.ogay.wta.feature.common.TappoConfirmDialog
import cn.ogay.wta.feature.history.RoomHistoryController
import cn.ogay.wta.feature.login.LoginActivity
import cn.ogay.wta.feature.room.RoomPageController
import cn.ogay.wta.feature.settings.SettingsPageController
import cn.ogay.wta.feature.settings.installedVersionName
import cn.ogay.wta.feature.synthesis.SynthesisPageController
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch

/**
 * Hosts the five-tab main UI. All pages are inflated once and toggled by
 * visibility so RecyclerView state and scroll positions survive tab switches.
 */
class MainActivity : AppCompatActivity() {
    private val viewModel: MainViewModel by viewModels {
        val container = (application as WtaApplication).container
        MainViewModel.Factory(
            sessionManager = container.sessionManager,
            initializer = container.appInitializer,
            catalogRepository = container.catalogRepository,
            collectionRepository = container.collectionRepository,
            appearanceRepository = container.appearanceRepository,
            openChestAction = container.chestRepository::openChest,
        )
    }
    private lateinit var binding: ActivityMainBinding
    private var settingsController: SettingsPageController? = null
    private var roomPageController: RoomPageController? = null
    private val switchDialog = TappoConfirmDialog(this)
    private val updateDialog = AppUpdateDialog(this)
    private var leaving = false
    private val selectedTab = MutableStateFlow(TAB_BAG)
    private val peekingTab = MutableStateFlow<Int?>(null)
    private var navInitialized = false
    private var hideTaskCard = false
    private val navItems = ArrayList<NavItem>()
    private val createdTabs = mutableSetOf<Int>()
    private lateinit var notice: NoticeTransition

    private data class NavItem(
        val page: View,
        val tab: TextView,
        val iconRes: Int,
        val activeIconRes: Int,
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.paperPanel.background = PaperBackgroundDrawable(this, lifecycleScope)
        binding.paperPanel.clipToOutline = true
        notice = NoticeTransition(binding.appNotice)
        applyInsets()

        if (viewModel.sessionState.value !is SessionState.SignedIn) {
            navigateToLogin()
            return
        }

        backgroundMainOnBack(::moveTaskToBack)
        binding.initRetryButton.setOnClickListener { viewModel.retrySync() }
        // The export activity result must register before STARTED.
        val container = (application as WtaApplication).container
        settingsController = SettingsPageController(
            this, binding.settingsPage, viewModel, container, tabVisible(TAB_SETTINGS),
        )
        setupNavigation(savedInstanceState)
        observe()
        checkForUpdatesOnLaunch(container)
    }

    private fun checkForUpdatesOnLaunch(container: AppContainer) {
        val currentVersion = installedVersionName()
        lifecycleScope.launch {
            val update = container.appUpdateChecker.checkAuto(currentVersion) ?: return@launch
            if (!leaving && !isFinishing && !isDestroyed && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                showUpdateDialog(update, currentVersion, container)
            }
        }
    }

    private fun showUpdateDialog(info: AppUpdateInfo, currentVersion: String, container: AppContainer) {
        updateDialog.show(
            currentVersion = currentVersion,
            info = info,
            allowIgnore = true,
            onIgnoreVersion = { version ->
                lifecycleScope.launch { container.appUpdateChecker.ignoreVersion(version) }
            },
            onOpenUrl = { url ->
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, url.toUri()))
                } catch (_: ActivityNotFoundException) {
                    notice.show(getString(R.string.update_browser_unavailable))
                }
            },
        )
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (hideTaskCard) applyExcludeFromRecents(true)
        if (!leaving) takeRequestedTab(intent)?.let { selectTab(it) }
    }

    override fun onResume() {
        super.onResume()
        if (hideTaskCard) applyExcludeFromRecents(true)
        settingsController?.onResume()
        roomPageController?.onResume()
        if (!leaving) {
            restoreOverlays()
            if (viewModel.sessionState.value is SessionState.SignedIn) {
                val sessionManager = (application as WtaApplication).container.sessionManager
                if (sessionManager.nextSilentSyncDelayMs() <= 0L) {
                    lifecycleScope.launch { sessionManager.syncProfileSilently() }
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(KEY_TAB, selectedTab.value)
    }

    private fun applyInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.mainRoot) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime(),
            )
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        ViewCompat.requestApplyInsets(binding.mainRoot)
    }

    private fun setupNavigation(savedInstanceState: Bundle?) {
        navItems += listOf(
            NavItem(binding.bagPage.root, binding.navBag, R.drawable.ic_nav_pet, R.drawable.ic_nav_pet_active),
            NavItem(binding.atlasPage.root, binding.navAtlas, R.drawable.ic_nav_atlas, R.drawable.ic_nav_atlas_active),
            NavItem(
                binding.synthesisPage.root, binding.navSynthesis,
                R.drawable.ic_nav_synthesis, R.drawable.ic_nav_synthesis_active,
            ),
            NavItem(binding.onlinePage.root, binding.navOnline, R.drawable.ic_nav_room, R.drawable.ic_nav_room_active),
            NavItem(binding.settingsPage.root, binding.navSettings, R.drawable.ic_nav_me, R.drawable.ic_nav_me_active),
        )
        navItems.forEachIndexed { index, item ->
            bindTabIcons(item)
            item.tab.setOnClickListener { selectTab(index, animate = true) }
        }
        val initialTab = (takeRequestedTab(intent) ?: savedInstanceState?.getInt(KEY_TAB, TAB_BAG) ?: TAB_BAG)
            .coerceIn(navItems.indices)
        preparePage(initialTab)
        binding.paperPanel.attach(
            pageViews = navItems.map { it.page },
            initialIndex = initialTab,
            onPeek = ::onPeekTab,
            onSelect = ::applySelectedTab,
        )
        applySelectedTab(initialTab, force = true)
        navInitialized = true
    }

    /** Reserve the original icon box while decoding both nodpi states off the UI thread. */
    private fun bindTabIcons(item: NavItem) {
        val side = resources.getDimensionPixelSize(R.dimen.nav_icon_size)
        val icons = StateListDrawable().apply { setBounds(0, 0, side, side) }
        item.tab.setCompoundDrawables(null, icons, null, null)
        val source = applicationContext.resources
        lifecycleScope.launch {
            bundledArt.load(source, item.activeIconRes)?.let {
                icons.addState(intArrayOf(android.R.attr.state_selected), it.toDrawable(resources))
            }
            bundledArt.load(source, item.iconRes)?.let {
                icons.addState(StateSet.WILD_CARD, it.toDrawable(resources))
            }
        }
    }

    /** Keep XML and scroll state in place, but only construct adapters, slots and dialogs on first use. */
    private fun preparePage(tab: Int) {
        if (!createdTabs.add(tab) || tab == TAB_SETTINGS) return
        val container = (application as WtaApplication).container
        val visible = tabVisible(tab)
        when (tab) {
            TAB_BAG -> {
                val chestEvents = merge(
                    container.sessionManager.profile,
                    container.clicks.state,
                    container.serverClock.synced,
                    container.chestRepository.openingPlace,
                    container.chestRepository.clockSyncing,
                    container.chestRepository.stateVersion,
                )
                BagPageController(
                    activity = this,
                    binding = binding.bagPage,
                    viewModel = viewModel,
                    imageStore = container.imageStore,
                    visible = visible,
                    chestSnapshot = { container.chestRepository.snapshot() },
                    chestEvents = chestEvents,
                    onEnsureChestClock = { container.chestRepository.ensureClockSynced(force = it) },
                    autoOpenChest = container.appSettingsStore.autoOpenChest,
                )
            }
            TAB_ATLAS -> AtlasPageController(this, binding.atlasPage, viewModel, container.imageStore, visible)
            TAB_SYNTHESIS -> SynthesisPageController(
                this, binding.synthesisPage, viewModel, container.imageStore, visible,
            )
            TAB_ONLINE -> {
                roomPageController = RoomPageController(
                    this, binding.onlinePage, container.roomManager, container.catalogRepository,
                    container.roomOverlayStore, visible, viewModel::postMessage,
                )
                RoomHistoryController(this, binding.onlinePage, container, visible, viewModel::postMessage)
            }
        }
    }

    private fun tabVisible(tab: Int): Flow<Boolean> =
        combine(selectedTab, peekingTab) { selected, peek -> selected == tab || peek == tab }

    private fun onPeekTab(tab: Int?) {
        if (tab != null) preparePage(tab)
        peekingTab.value = tab
    }

    /** Route tab switches through TabSwipeLayout so taps and swipes share one animation owner. */
    private fun selectTab(index: Int, animate: Boolean = false) {
        val target = index.coerceIn(navItems.indices)
        if (!navInitialized) return
        if (target == selectedTab.value) {
            binding.paperPanel.selectPage(target, animate = false)
            return
        }
        preparePage(target)
        binding.paperPanel.selectPage(target, animate = animate)
    }

    private fun applySelectedTab(currentTab: Int, force: Boolean = false) {
        val firstRender = force || !navInitialized
        selectedTab.value = currentTab
        peekingTab.value = null
        val cream = ContextCompat.getColor(this, R.color.wuwa_accent)
        val heading = ContextCompat.getColor(this, R.color.wuwa_text_primary)
        navItems.forEachIndexed { itemIndex, item ->
            val active = itemIndex == currentTab
            if (!firstRender && item.tab.isSelected == active) return@forEachIndexed
            item.tab.setBackgroundResource(if (active) R.drawable.bg_nav_active else 0)
            item.tab.setTextColor(if (active) heading else cream)
            item.tab.isSelected = active
            item.tab.typeface = androidx.core.content.res.ResourcesCompat.getFont(
                this,
                if (active) R.font.wuwa_bold else R.font.wuwa_medium,
            )
        }
    }

    /** Consume overlay navigation extras before creating the initial page, including after a cold launch. */
    private fun takeRequestedTab(intent: Intent): Int? {
        val openSettings = intent.getBooleanExtra(EXTRA_OPEN_SETTINGS, false)
        val openOnline = intent.getBooleanExtra(EXTRA_OPEN_ONLINE, false)
        if (!openSettings && !openOnline) return null
        setIntent(
            Intent(intent).apply {
                removeExtra(EXTRA_OPEN_SETTINGS)
                removeExtra(EXTRA_OPEN_ONLINE)
            },
        )
        return if (openSettings) TAB_SETTINGS else TAB_ONLINE
    }

    /** Restore both window sets without starting a service or keeping this activity alive. */
    private fun restoreOverlays() {
        val container = (application as WtaApplication).container
        container.overlays.showMembers()
        lifecycleScope.launch {
            val config = container.petOverlayStore.config.first()
            if (!config.enabled) return@launch
            if (Settings.canDrawOverlays(this@MainActivity)) {
                container.overlays.showSelf()
            } else {
                container.petOverlayStore.setEnabled(false)
            }
        }
    }

    private fun observe() {
        val container = (application as WtaApplication).container
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    viewModel.sessionState.collect { state ->
                        if (state is SessionState.SignedOut) navigateToLogin()
                    }
                }
                launch {
                    container.appSettingsStore.hideTaskCard.collect { hidden ->
                        hideTaskCard = hidden
                        applyExcludeFromRecents(hidden)
                    }
                }
                launch {
                    viewModel.initializationState.collect(::renderInitialization)
                }
                launch {
                    viewModel.pendingSwitch.collect { request ->
                        if (request == null) switchDialog.dismiss() else confirmSwitch(request)
                    }
                }
                launch {
                    viewModel.messages.collect(notice::show)
                }
                launch {
                    container.autoChestOpener.rewards.collect { reward ->
                        val name = reward.name?.takeIf { it.isNotBlank() }
                            ?: getString(R.string.chest_reward_unknown_name, reward.assetId)
                        val badge = getString(ChestRewardDialog.badgeLabelRes(reward))
                        notice.show(getString(R.string.chest_auto_opened, name, badge))
                    }
                }
                launch {
                    container.roomManager.managementFeedback.collect(::showManagementFeedback)
                }
                launch {
                    container.roomManager.state.collect { state ->
                        if (state.roomNo != null) {
                            container.overlays.showMembers()
                        }
                    }
                }
            }
        }
    }

    /** Show only definite results as success, even if the action finished after a tab change. */
    private fun showManagementFeedback(feedback: RoomManagementFeedback) {
        val message = when (feedback) {
            RoomManagementFeedback.Removed -> R.string.room_kick_done
            RoomManagementFeedback.Transferred -> R.string.room_transfer_done
            RoomManagementFeedback.Unconfirmed -> R.string.room_management_uncertain
        }
        notice.show(getString(message))
    }

    /** A single confirmation surface handles changes from the bag, atlas and random outfit action. */
    private fun confirmSwitch(request: PendingSwitch) {
        switchDialog.show(
            title = getString(R.string.bag_switch_title),
            message = getString(R.string.bag_switch_warning),
            confirmLabel = getString(R.string.bag_switch_confirm),
            rememberLabel = getString(R.string.bag_switch_remember),
            onCancel = { viewModel.cancelSwitch(request) },
            onConfirm = { remember -> viewModel.confirmSwitch(request, remember) },
        )
    }

    /** Settle an interrupted switch before the same view tree returns to the foreground. */
    override fun onStop() {
        binding.paperPanel.finishAnimations()
        notice.finish()
        super.onStop()
    }

    override fun onDestroy() {
        switchDialog.dismiss()
        updateDialog.dismiss()
        super.onDestroy()
    }

    private fun renderInitialization(state: InitializationState) {
        when (state) {
            InitializationState.Idle,
            InitializationState.Running,
            InitializationState.Ready,
            -> binding.initBanner.isVisible = false

            is InitializationState.Failed -> {
                binding.initBanner.isVisible = true
                binding.initErrorText.text = getString(
                    R.string.init_banner_error,
                    state.error.displayText(),
                )
            }
        }
    }

    private fun navigateToLogin() {
        if (leaving) return
        leaving = true
        startActivity(
            Intent(this, LoginActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK),
        )
        finish()
    }

    companion object {
        private const val KEY_TAB = "main_tab"
        private const val TAB_BAG = 0
        private const val TAB_ATLAS = 1
        private const val TAB_SYNTHESIS = 2
        private const val TAB_ONLINE = 3
        private const val TAB_SETTINGS = 4
        const val EXTRA_OPEN_SETTINGS = "open_settings"
        const val EXTRA_OPEN_ONLINE = "open_online"
    }
}

/** Login is the launcher, so Android's Back-to-Home default does not cover the signed-in screen. */
internal fun OnBackPressedDispatcherOwner.backgroundMainOnBack(moveTaskToBack: (Boolean) -> Boolean) {
    onBackPressedDispatcher.addCallback(this) {
        if (moveTaskToBack(true)) return@addCallback
        // If the task cannot move, delegate once without dispatching back to this callback.
        isEnabled = false
        try {
            onBackPressedDispatcher.onBackPressed()
        } finally {
            isEnabled = true
        }
    }
}
