package cn.ogay.wta.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import cn.ogay.wta.core.data.AndroidAutoChestAlarmScheduler
import cn.ogay.wta.core.data.AppInitializer
import cn.ogay.wta.core.data.AppSettingsStore
import cn.ogay.wta.core.data.AppUpdateChecker
import cn.ogay.wta.core.data.AppearanceRepository
import cn.ogay.wta.core.data.AutoChestOpener
import cn.ogay.wta.core.data.BagNoticeStore
import cn.ogay.wta.core.data.CatalogRepository
import cn.ogay.wta.core.data.ChestRepository
import cn.ogay.wta.core.data.ClickStore
import cn.ogay.wta.core.data.ClickSync
import cn.ogay.wta.core.data.CollectionRepository
import cn.ogay.wta.core.data.DataStoreSessionStore
import cn.ogay.wta.core.data.FileCatalogCache
import cn.ogay.wta.core.data.KuroAppearanceApi
import cn.ogay.wta.core.data.KuroAuthApi
import cn.ogay.wta.core.data.KuroCatalogRemoteSource
import cn.ogay.wta.core.data.KuroChestApi
import cn.ogay.wta.core.data.KuroCollectionApi
import cn.ogay.wta.core.data.KuroRoomApi
import cn.ogay.wta.core.data.PetOverlayStore
import cn.ogay.wta.core.data.PresetAutoRotator
import cn.ogay.wta.core.data.RoomHistoryStore
import cn.ogay.wta.core.data.RoomManager
import cn.ogay.wta.core.data.RoomOverlayStore
import cn.ogay.wta.core.data.ServerClock
import cn.ogay.wta.core.data.SessionManager
import cn.ogay.wta.core.data.SessionTokenHolder
import cn.ogay.wta.core.data.WriteGate
import cn.ogay.wta.core.data.confirmedRoom
import cn.ogay.wta.core.media.ImageStore
import cn.ogay.wta.core.network.ApiClient
import cn.ogay.wta.core.network.ApiConfig
import cn.ogay.wta.core.network.BrowserHeaderOptions
import cn.ogay.wta.core.network.ClientHeaderOptions
import cn.ogay.wta.core.network.HeaderInterceptor
import cn.ogay.wta.core.network.OkHttpTransport
import cn.ogay.wta.core.network.PublicJsonClient
import cn.ogay.wta.core.network.RetryPolicy
import cn.ogay.wta.core.network.getOrNull
import cn.ogay.wta.input.TouchBinding
import cn.ogay.wta.input.TouchCounting
import cn.ogay.wta.input.TouchMode
import cn.ogay.wta.input.WindowTouches
import cn.ogay.wta.overlay.PetOverlays
import cn.ogay.wta.overlay.PetWindowSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Manual composition root for the single-module app. All network, session and
 * catalog dependencies are process-scoped and built lazily from the application.
 */
class AppContainer(
    context: Context,
    apiBaseUrl: String = ApiConfig.DEFAULT_API_BASE_URL,
) {
    private val appContext = context.applicationContext
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val baseUrl = apiBaseUrl.trimEnd('/')
    private val browserHeaders = if (ApiConfig.BROWSER_HEADERS_ENABLED) {
        BrowserHeaderOptions()
    } else {
        null
    }
    private val blmIdentityStore = if (browserHeaders?.useBlmHeaders == true) {
        PreferencesBlmIdentityStore(appContext)
    } else {
        null
    }

    private val json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
        isLenient = true
        encodeDefaults = true
        explicitNulls = false
    }
    private val tokenHolder = SessionTokenHolder()
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .callTimeout(45, TimeUnit.SECONDS)
        .addInterceptor(
            HeaderInterceptor(
                options = ClientHeaderOptions(
                    apiOrigin = baseUrl.toHttpUrl(),
                    browser = browserHeaders,
                ),
                tokenProvider = tokenHolder,
                blmIdentityStore = blmIdentityStore,
            ),
        )
        .build()
    private val transport = OkHttpTransport(httpClient)
    private val socketClient = httpClient.newBuilder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .writeTimeout(0, TimeUnit.MILLISECONDS)
        .callTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(25, TimeUnit.SECONDS)
        .build()
    private val retryPolicy = RetryPolicy()
    private val apiClient = ApiClient(
        baseUrl = baseUrl,
        transport = transport,
        json = json,
        retryPolicy = retryPolicy,
    )
    private val authApi = KuroAuthApi(apiClient, json)
    private val sessionStore = DataStoreSessionStore(appContext)

    val sessionManager = SessionManager(
        store = sessionStore,
        authApi = authApi,
        tokenHolder = tokenHolder,
    )
    private val publicJsonClient = PublicJsonClient(
        transport = transport,
        json = json,
        retryPolicy = retryPolicy,
    )
    val serverClock = ServerClock(apiClient)
    val catalogRepository = CatalogRepository(
        remote = KuroCatalogRemoteSource(
            apiClient = apiClient,
            publicJsonClient = publicJsonClient,
            onServerTime = serverClock::record,
        ),
        cache = FileCatalogCache(
            file = File(File(appContext.filesDir, "catalog"), "catalog.json"),
            json = json,
            ioDispatcher = Dispatchers.IO,
        ),
        ioDispatcher = Dispatchers.IO,
        refreshScope = appScope,
    )
    private val writeGate = WriteGate()
    val collectionRepository = CollectionRepository(
        api = KuroCollectionApi(apiClient),
        writeGate = writeGate,
        profileProvider = { sessionManager.profile.value },
        catalogProvider = { catalogRepository.catalog },
        onBagsLoaded = catalogRepository::onBagsLoaded,
        noticeStore = BagNoticeStore(appContext),
        onAuthFailure = { sessionManager.invalidateCurrentSession() },
        ioDispatcher = Dispatchers.IO,
    )
    val appearanceRepository = AppearanceRepository(
        api = KuroAppearanceApi(apiClient, json),
        sessionManager = sessionManager,
        catalogProvider = {
            catalogRepository.catalog ?: catalogRepository.ensureLoaded().getOrNull()
        },
        writeGate = writeGate,
        ioDispatcher = Dispatchers.IO,
    )
    val appInitializer = AppInitializer(
        sessionManager = sessionManager,
        catalogRepository = catalogRepository,
        collectionLoader = collectionRepository,
        syncServerClock = {
            if (!serverClock.synced.value) serverClock.sync()
        },
    )
    val imageStore = ImageStore(
        cacheDir = File(appContext.cacheDir, "images"),
        transport = transport,
        ioDispatcher = Dispatchers.IO,
    )
    internal val screen = DeviceScreen(appContext, appScope)
    internal val windowTouches = WindowTouches()
    internal val overlays = PetOverlays(appContext, this)
    val petWindows = PetWindowSession()
    val appSettingsStore = AppSettingsStore(appContext)
    private val updateHttpClient = httpClient.newBuilder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .callTimeout(8, TimeUnit.SECONDS)
        .build()
    val appUpdateChecker = AppUpdateChecker(
        publicJsonClient = PublicJsonClient(
            transport = OkHttpTransport(updateHttpClient),
            json = json,
            retryPolicy = RetryPolicy(maxAttempts = 1),
        ),
        appSettingsStore = appSettingsStore,
    )
    val petOverlayStore = PetOverlayStore(appContext)
    val roomOverlayStore = RoomOverlayStore(appContext)
    val roomManager = RoomManager(
        api = KuroRoomApi(apiClient),
        sessionManager = sessionManager,
        tokenProvider = { tokenHolder.token() },
        writeGate = writeGate,
        webSocketFactory = socketClient,
        baseUrl = baseUrl,
        ioDispatcher = Dispatchers.IO,
        networkAvailable = ::networkAvailable,
        onRoomExited = { roomOverlayStore.clearMemberPositions() },
    ).also { it.start() }

    internal val clicks = ClickSync(sessionManager, ClickStore(appContext), writeGate, roomManager::clickLinks)
    internal val chestRepository = ChestRepository(
        api = KuroChestApi(apiClient),
        sessionManager = sessionManager,
        clickSync = clicks,
        collectionRepository = collectionRepository,
        serverClock = serverClock,
        catalogProvider = { catalogRepository.catalog },
        writeGate = writeGate,
        ioDispatcher = Dispatchers.IO,
    )
    internal val autoChestOpener = AutoChestOpener(
        scope = appScope,
        enabled = appSettingsStore.autoOpenChest,
        unlocked = screen.unlocked,
        sessionManager = sessionManager,
        chestRepository = chestRepository,
        clickState = clicks.state,
        alarmScheduler = AndroidAutoChestAlarmScheduler(appContext),
        networkAvailable = ::networkAvailable,
    ).also { it.start() }
    internal val presetAutoRotator = PresetAutoRotator(
        scope = appScope,
        configFlow = appSettingsStore.presetRotation,
        unlocked = screen.unlocked,
        sessionState = sessionManager.state,
        loginEpoch = sessionManager.loginEpoch,
        profileProvider = { sessionManager.profile.value },
        collectionState = collectionRepository.state,
        ensurePresetsLoaded = collectionRepository::ensurePresetsLoaded,
        applyPreset = appearanceRepository::applyPreset,
        saveSchedule = { nextAtMs, lastPresetId ->
            appSettingsStore.updatePresetRotation { current ->
                if (!current.enabled) {
                    current
                } else {
                    current.copy(nextRotateAtMs = nextAtMs, lastPresetId = lastPresetId)
                }
            }
        },
        networkAvailable = ::networkAvailable,
    ).also { it.start() }
    internal val touchCounting = TouchCounting(
        session = sessionManager,
        clicks = clicks,
        unlocked = screen.unlocked,
    ) { mode, interactive ->
        when (mode) {
            TouchMode.WINDOW -> windowTouches.signals(screen.unlocked, screen::isUnlocked)
            TouchMode.SHIZUKU, TouchMode.ROOT ->
                TouchBinding(appContext, mode, interactive).signals(screen.unlocked, screen::isUnlocked)
        }
    }
    internal val roomHistory = RoomHistoryStore(appContext)

    init {
        appScope.launch {
            combine(sessionManager.profile, roomManager.state, ::confirmedRoom).distinctUntilChanged().collect { visit ->
                if (visit != null) roomHistory.record(visit.first, visit.second)
            }
        }
    }

    private fun networkAvailable(): Boolean {
        val manager = appContext.getSystemService(ConnectivityManager::class.java) ?: return true
        val network = manager.activeNetwork ?: return false
        val capabilities = manager.getNetworkCapabilities(network) ?: return false
        return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }
}
