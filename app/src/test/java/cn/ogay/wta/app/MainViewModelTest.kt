package cn.ogay.wta.app

import cn.ogay.wta.core.data.AppInitializer
import cn.ogay.wta.core.data.AppearanceApi
import cn.ogay.wta.core.data.AppearanceRepository
import cn.ogay.wta.core.data.AuthApi
import cn.ogay.wta.core.data.CatalogCache
import cn.ogay.wta.core.data.CatalogRepository
import cn.ogay.wta.core.data.CatalogRemoteSource
import cn.ogay.wta.core.data.CollectionApi
import cn.ogay.wta.core.data.CollectionRepository
import cn.ogay.wta.core.data.InitializationState
import cn.ogay.wta.core.data.IssuedToken
import cn.ogay.wta.core.data.SessionManager
import cn.ogay.wta.core.data.SessionStore
import cn.ogay.wta.core.data.SessionTokenHolder
import cn.ogay.wta.core.data.StoredSession
import cn.ogay.wta.core.data.SynthesisDraft
import cn.ogay.wta.core.data.SynthesisMode
import cn.ogay.wta.core.data.TokenPolicy
import cn.ogay.wta.core.data.WriteGate
import cn.ogay.wta.core.model.AppearanceSelection
import cn.ogay.wta.core.model.OutfitMode
import cn.ogay.wta.core.model.AppearanceSlot
import cn.ogay.wta.core.model.AssetType
import cn.ogay.wta.core.model.CatalogItem
import cn.ogay.wta.core.model.CollectionCardModel
import cn.ogay.wta.core.model.Rarity
import cn.ogay.wta.core.model.BagAsset
import cn.ogay.wta.core.model.Catalog
import cn.ogay.wta.core.model.PresetEntry
import cn.ogay.wta.core.model.SynthesisResult
import cn.ogay.wta.core.model.UserProfile
import cn.ogay.wta.core.network.ApiError
import cn.ogay.wta.core.network.ApiErrorKind
import cn.ogay.wta.core.network.ApiResult
import cn.ogay.wta.feature.atlas.AtlasCategory
import cn.ogay.wta.feature.atlas.AtlasFilterState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression guard for account switching: a new signed-in screen (new
 * MainViewModel after logout/login) must clear the previous account's bag and
 * presets and trigger a fresh collection load even when AppInitializer was
 * already Ready.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MainViewModelTest {
    @Test
    fun newSignedInScreenDropsPreviousAccountCollectionAndReloads() = withScreen { screen, api, notices ->
        assertTrue(screen.initializationState.value is InitializationState.Ready)
        assertEquals(listOf(22), screen.collectionState.value.bags.map { it.assetId })
        assertEquals(2, api.bagCalls)
        assertTrue(notices.isEmpty())
    }

    /** A page reuses the repository snapshot even when a filter or the inventory changes. */
    @Test
    fun screenDoesNotRebuildThePublishedCatalogIndex() = withScreen { screen, _, _ ->
        val index = requireNotNull(screen.catalogIndex.value)
        assertTrue(index === index.catalog.index)
        screen.showBag(screen.bagQuery.value.more(24))
        screen.refreshBags()
        assertTrue(index === screen.catalogIndex.value)
    }

    /** Refresh errors must not become a positive notification. */
    @Test
    fun failedRefreshReportsTheReadError() = withScreen { screen, api, notices ->
        api.bagResult = ApiResult.Failure(ApiError(ApiErrorKind.NETWORK, requestId = "read"))
        screen.refreshBags()
        assertTrue(notices.single().contains("read"))
        assertTrue(notices.none { it.contains("背包已刷新") })
        assertEquals(22, screen.collectionState.value.bags.single().assetId)
    }

    /** A committed reward is still visible if the following read fails. */
    @Test
    fun confirmedWritesReportPendingInventoryWithoutLosingRewards() = withScreen { screen, api, notices ->
        api.bagResult = ApiResult.Failure(ApiError(ApiErrorKind.NETWORK))
        screen.editSynthesis(sameLevelDraft())
        screen.synthesize()
        assertEquals(1, screen.synthesisResult.value?.assetId)
        assertTrue(notices.single().contains("合成成功"))
        assertTrue(notices.single().contains("待同步"))
        api.bagResult = ApiResult.Success(listOf(bag(22)))
        screen.refreshBags()
        api.bagResult = ApiResult.Failure(ApiError(ApiErrorKind.TIMEOUT))
        screen.redeem("WELCOME")
        assertTrue(notices.last().contains("兑换成功"))
        assertTrue(notices.last().contains("待同步"))
        assertEquals(5, api.bagCalls)
    }

    /** Consumable feedback belongs to each success, even for two identical rewards. */
    @Test
    fun repeatedRewardRevealsOncePerWriteAndClearsOnlyConsumedMaterials() = withScreen { screen, _, _ ->
        val draft = sameLevelDraft().copy(protectFavorites = true)
        repeat(2) {
            screen.editSynthesis(draft)
            screen.synthesize()
            val reward = requireNotNull(screen.synthesisResult.value)
            assertTrue(screen.takeSynthesisReveal(reward))
            assertTrue(!screen.takeSynthesisReveal(reward))
            assertEquals(draft.copy(selected = emptyList()), screen.synthesisDraft)
        }
        screen.editSynthesis(SynthesisDraft())
        assertEquals(null, screen.synthesisResult.value)
    }

    /** Neither rejection nor a later refresh should silently refill the draft or show a reward. */
    @Test
    fun rejectedWriteKeepsDraftAndLaterInventoryChangesTrimIt() = withScreen { screen, api, notices ->
        api.synthesis = ApiResult.Failure(ApiError(ApiErrorKind.BUSINESS, code = 31111, requestId = "rejected"))
        screen.editSynthesis(sameLevelDraft())
        screen.synthesize()
        assertEquals(sameLevelDraft(), screen.synthesisDraft)
        assertEquals(null, screen.synthesisResult.value)
        assertTrue(notices.single().contains("rejected"))
        api.bagResult = ApiResult.Success(listOf(bag(22).copy(quantity = 3)))
        screen.refreshBags()
        screen.editSynthesis(screen.synthesisDraft)
        assertEquals(listOf(22, 22), screen.synthesisDraft.selected)
    }

    /** A recreated controller reads the same filters, mode and protection policy, not a fresh default. */
    @Test
    fun retainedQueriesAndDraftRespondToStarProtection() = withScreen { screen, _, _ ->
        val filter = AtlasFilterState(AtlasCategory.EMOTE, roleId = 1, missingOnly = true, limit = 120)
        screen.showAtlas(filter)
        screen.editSynthesis(sameLevelDraft())
        screen.toggleFavorite(card(22, AssetType.EMOTE))
        screen.editSynthesis(screen.synthesisDraft.copy(protectFavorites = true))
        assertEquals(filter, screen.atlasFilters.value)
        assertEquals(SynthesisMode.SAME_LEVEL, screen.synthesisDraft.mode)
        assertTrue(screen.synthesisDraft.selected.isEmpty())
        assertTrue(screen.synthesisDraft.protectFavorites)
    }

    /** A successful response must not leak to the next account or replay after logout. */
    @Test
    fun logoutRetiresRewardAndSelectedMaterials() = withScreen { screen, _, _ ->
        screen.editSynthesis(sameLevelDraft())
        screen.synthesize()
        val earned = requireNotNull(screen.synthesisResult.value)
        screen.editSynthesis(sameLevelDraft())
        screen.logout()
        assertEquals(SynthesisDraft(), screen.synthesisDraft)
        assertTrue(screen.synthesisDraft.selected.isEmpty())
        assertEquals(null, screen.synthesisResult.value)
        assertTrue(!screen.takeSynthesisReveal(earned))
    }

    /** Five spare copies from the signed-in screen fixture. */
    private fun sameLevelDraft() = SynthesisDraft(SynthesisMode.SAME_LEVEL, selected = List(5) { 22 })

    /** A worn accessory sends zero instead of silently putting it on again. */
    @Test
    fun usingEquippedAccessoryUnequipsOnlyTheAccessory() = withScreen { screen, _, _ ->
        screen.useItem(card(9, AssetType.ACCESSORY, equipped = true))
        val result = requireNotNull(screen.profile.value)
        assertEquals(0, result.accessory?.id ?: 0)
        assertEquals(1, result.character?.id)
        assertEquals(listOf(22, 23), result.emote.map { it.id })
    }

    /** Cancel, confirm and a duplicate confirmation all go through the same pending choice. */
    @Test
    fun pendingCharacterChangeDoesNotWriteUntilConfirmed() = withScreen { screen, _, notices ->
        val target = card(2, AssetType.CHARACTER_SKIN)
        screen.useItem(target)
        assertEquals(1, screen.profile.value?.character?.id)
        assertTrue(notices.isEmpty())
        val first = requireNotNull(screen.pendingSwitch.value)
        screen.cancelSwitch(first)
        assertEquals(null, screen.pendingSwitch.value)
        screen.useItem(target)
        val second = requireNotNull(screen.pendingSwitch.value)
        screen.confirmSwitch(second, false)
        screen.confirmSwitch(second, false)
        assertEquals(2, screen.profile.value?.character?.id)
        assertEquals(listOf(23), screen.profile.value?.emote?.map { it.id })
        assertEquals(1, notices.size)
    }

    /** Applying a preset needs the same confirmation, but updating an exact match avoids it. */
    @Test
    fun presetApplyChecksForUnsavedOutfitAndTracksChosenId() = withScreen { screen, api, _ ->
        val preset = PresetEntry(4, 2)
        api.presetResult = ApiResult.Success(listOf(preset))
        screen.retrySync()
        screen.applyPreset(preset)
        val request = requireNotNull(screen.pendingSwitch.value)
        assertEquals(1, screen.profile.value?.character?.id)
        screen.cancelSwitch(request)
        screen.saveCurrentPreset()
        screen.applyPreset(preset)
        assertEquals(null, screen.pendingSwitch.value)
        assertEquals(4, screen.selectedPresetId.value)
        assertEquals(2, screen.profile.value?.character?.id)
        screen.deletePreset(4)
        assertEquals(null, screen.selectedPresetId.value)
    }

    /** A confirmation that outlived the equipped outfit must never overwrite a subsequent edit. */
    @Test
    fun staleCharacterConfirmationCannotReplaceANewerOutfit() = withScreen { screen, _, notices ->
        screen.useItem(card(2, AssetType.CHARACTER_SKIN))
        val request = requireNotNull(screen.pendingSwitch.value)
        screen.removeEmote(22)
        screen.confirmSwitch(request, true)
        assertEquals(1, screen.profile.value?.character?.id)
        assertEquals(listOf(23), screen.profile.value?.emote?.map { it.id })
        assertTrue(notices.last().contains("重新选择"))
    }

    /** A repeated click with the pre-write card cannot invert the favorite a second time. */
    @Test
    fun quickFavoriteUsesTheLastAcknowledgedFlag() = withScreen { screen, api, _ ->
        val item = card(22, AssetType.EMOTE)
        screen.toggleFavorite(item)
        screen.toggleFavorite(item)
        assertTrue(screen.collectionState.value.bags.single().favorite)
        assertEquals(listOf(true), api.favoriteValues)
        screen.toggleFavorite(item.copy(favorite = true))
        assertEquals(listOf(true, false), api.favoriteValues)
    }

    /** Minimal owned card from the same fake account as the signed-in screen. */
    /** An acknowledged random draw cannot consume a stale inventory after a failed refresh. */
    @Test
    fun randomConfirmationRechecksInventoryBeforeWriting() = withScreen { screen, api, notices ->
        api.bagResult = ApiResult.Success(listOf(bag(2).copy(assetType = "character_skin")))
        screen.refreshBags()
        screen.randomizeOutfit(OutfitMode.FULL)
        val request = requireNotNull(screen.pendingSwitch.value)
        api.bagResult = ApiResult.Success(emptyList())
        screen.refreshBags()
        screen.confirmSwitch(request, remember = false)
        assertEquals(1, screen.profile.value?.character?.id)
        assertTrue(notices.last().contains("变化"))
    }

    /** Confirm once and apply the original draw, never a second random selection. */
    @Test
    fun confirmedRandomDrawUsesCapturedTarget() = withScreen { screen, api, _ ->
        api.bagResult = ApiResult.Success(listOf(bag(2).copy(assetType = "character_skin")))
        screen.refreshBags()
        screen.randomizeOutfit(OutfitMode.FULL)
        val request = requireNotNull(screen.pendingSwitch.value)
        assertEquals(1, screen.profile.value?.character?.id)
        screen.confirmSwitch(request, remember = false)
        assertEquals(2, screen.profile.value?.character?.id)
        assertTrue(screen.profile.value!!.emote.isEmpty())
    }

    private fun card(id: Int, type: AssetType, equipped: Boolean = false) = CollectionCardModel(
        id, type, "测试", Rarity.COMMON, null, 1, owned = true, favorite = false, equipped = equipped,
    )

    /** Start a real signed-in screen over a previous collection snapshot, with observed notices. */
    private fun withScreen(check: (MainViewModel, FakeCollectionApi, List<String>) -> Unit) = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val profile = UserProfile(
                id = 1, nickname = "tester", playerId = "123456789",
                character = AppearanceSlot(1), accessory = AppearanceSlot(9),
                emote = listOf(AppearanceSlot(22), AppearanceSlot(23)),
            )
            val auth = FakeAuthApi(profile)
            val session = SessionManager(FakeSessionStore(), auth, SessionTokenHolder())
            assertTrue(session.signInWithUid(123456789, 123456) is ApiResult.Success)

            val catalog = Catalog(
                fetchedAtEpochMs = 1L, assetsHost = "https://cdn.example",
                characters = listOf(1, 2).map { CatalogItem(it, AssetType.CHARACTER_SKIN, "角色$it", roleId = it) },
                emotes = listOf(
                    CatalogItem(22, AssetType.EMOTE, "专属", roleId = 1),
                    CatalogItem(23, AssetType.EMOTE, "通用"),
                ),
            )
            val catalogRepository = CatalogRepository(
                remote = FakeCatalogRemote(catalog),
                cache = FakeCatalogCache(),
                ioDispatcher = dispatcher,
            )
            val collectionApi = FakeCollectionApi()
            collectionApi.bagResult = ApiResult.Success(listOf(bag(11)))
            val collectionRepository = CollectionRepository(
                api = collectionApi,
                writeGate = WriteGate(),
                profileProvider = { session.profile.value },
                onAuthFailure = { session.invalidateCurrentSession() },
                catalogProvider = { catalogRepository.catalog },
                ioDispatcher = dispatcher,
            )
            val initializer = AppInitializer(session, catalogRepository, collectionRepository)
            initializer.initialize()
            assertTrue(initializer.state.value is InitializationState.Ready)
            assertEquals(listOf(11), collectionRepository.state.value.bags.map { it.assetId })
            assertEquals(1, collectionApi.bagCalls)
            assertEquals(1, auth.fetchCalls)

            collectionApi.bagResult = ApiResult.Success(listOf(bag(22).copy(quantity = 6)))

            val appearanceRepository = AppearanceRepository(
                api = FakeAppearanceApi(profile),
                sessionManager = session,
                catalogProvider = { catalogRepository.catalog },
                writeGate = WriteGate(),
                ioDispatcher = dispatcher,
            )
            val screen = MainViewModel(
                sessionManager = session,
                initializer = initializer,
                catalogRepository = catalogRepository,
                collectionRepository = collectionRepository,
                appearanceRepository = appearanceRepository,
            )
            testScheduler.advanceUntilIdle()
            assertEquals(1, auth.fetchCalls)
            val notices = mutableListOf<String>()
            backgroundScope.launch(dispatcher) { screen.messages.collect { notices.add(it) } }
            check(screen, collectionApi, notices)
        } finally {
            Dispatchers.resetMain()
        }
    }

    private fun bag(id: Int): BagAsset = BagAsset(
        assetId = id,
        assetType = "emote",
        assetName = "物品$id",
        quantity = 1,
        rarity = "common",
    )

    private class FakeSessionStore : SessionStore {
        var stored = StoredSession()
        override suspend fun read(): StoredSession = stored
        override suspend fun write(session: StoredSession) {
            stored = session
        }
    }

    private class FakeAuthApi(private val profile: UserProfile) : AuthApi {
        var fetchCalls = 0

        override suspend fun requestUidCode(playerId: Long): ApiResult<Unit> = ApiResult.Success(Unit)

        override suspend fun loginWithUid(playerId: Long, code: Int): ApiResult<IssuedToken> =
            ApiResult.Success(
                IssuedToken(
                    token = "token",
                    expireAtMs = System.currentTimeMillis() + TokenPolicy.DAY_MS * 20,
                ),
            )

        override suspend fun fetchProfile(token: String): ApiResult<UserProfile> {
            fetchCalls++
            return ApiResult.Success(profile)
        }

        override suspend fun renewToken(token: String): ApiResult<Long?> = ApiResult.Success(null)
    }

    private class FakeCatalogRemote(private val catalog: Catalog) : CatalogRemoteSource {
        override suspend fun fetch(): ApiResult<Catalog> = ApiResult.Success(catalog)
    }

    private class FakeCatalogCache : CatalogCache {
        override suspend fun read(): Catalog? = null
        override suspend fun write(catalog: Catalog) = Unit
    }

    private class FakeCollectionApi : CollectionApi {
        var bagResult: ApiResult<List<BagAsset>> = ApiResult.Success(emptyList())
        var presetResult: ApiResult<List<PresetEntry>> = ApiResult.Success(emptyList())
        var synthesis: ApiResult<SynthesisResult> = ApiResult.Success(SynthesisResult(1))
        var bagCalls = 0
        val favoriteValues = mutableListOf<Boolean>()

        override suspend fun listBags(): ApiResult<List<BagAsset>> {
            bagCalls++
            return bagResult
        }

        override suspend fun listPresets(): ApiResult<List<PresetEntry>> = presetResult

        override suspend fun setFavorite(assetId: Int, favorite: Boolean): ApiResult<Unit> {
            favoriteValues += favorite
            return ApiResult.Success(Unit)
        }

        override suspend fun createPreset(selection: AppearanceSelection): ApiResult<Int?> =
            ApiResult.Success(1)

        override suspend fun updatePreset(presetId: Int, selection: AppearanceSelection): ApiResult<Unit> =
            ApiResult.Success(Unit)

        override suspend fun deletePreset(presetId: Int): ApiResult<Unit> = ApiResult.Success(Unit)

        override suspend fun synthesize(assetIds: List<Int>, sameLevel: Boolean): ApiResult<SynthesisResult> =
            synthesis

        override suspend fun redeem(code: String): ApiResult<Unit> = ApiResult.Success(Unit)
    }

    private class FakeAppearanceApi(private val profile: UserProfile) : AppearanceApi {
        override suspend fun update(selection: AppearanceSelection): ApiResult<UserProfile> =
            ApiResult.Success(
                profile.copy(
                    character = AppearanceSlot(selection.characterAssetId),
                    accessory = AppearanceSlot(selection.accessoryAssetId),
                    emote = selection.emoteAssetIds.map { AppearanceSlot(it) },
                ),
            )
    }
}
