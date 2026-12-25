package cn.ogay.wta.core.data

import cn.ogay.wta.core.model.AppearanceSelection
import cn.ogay.wta.core.model.AppearanceSlot
import cn.ogay.wta.core.model.BagAsset
import cn.ogay.wta.core.model.Catalog
import cn.ogay.wta.core.model.PresetEmote
import cn.ogay.wta.core.model.PresetEntry
import cn.ogay.wta.core.model.SynthesisResult
import cn.ogay.wta.core.model.UserProfile
import cn.ogay.wta.core.network.ApiError
import cn.ogay.wta.core.network.ApiErrorKind
import cn.ogay.wta.core.network.ApiResult
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CollectionRepositoryTest {
    private val profile = UserProfile(
        id = 1,
        nickname = "tester",
        playerId = "123",
        character = AppearanceSlot(id = 1, name = "角色甲", x = 10, y = 11, myX = 12, myY = 13),
        accessory = AppearanceSlot(id = 100, name = "配件", x = 20, y = 21, myX = 22, myY = 23),
        emote = listOf(
            AppearanceSlot(id = 200, name = "表情甲"),
            AppearanceSlot(id = 201, name = "表情乙"),
        ),
    )

    @Test
    fun loadFetchesBagsThenPresetsAndSetsFlags() = runTest {
        val api = FakeCollectionApi().apply {
            bagResult = ApiResult.Success(listOf(bag(55)))
            presetResult = ApiResult.Success(listOf(preset(7)))
        }
        val repository = repository(api)

        repository.load(force = false)

        val state = repository.state.value
        assertEquals(listOf("bags", "presets"), api.events)
        assertEquals(1, state.bags.size)
        assertEquals(1, state.presets.size)
        assertTrue(state.bagsLoaded)
        assertTrue(state.presetsLoaded)
        assertNull(state.bagError)
        assertNull(state.presetError)
        assertFalse(state.refreshing)
    }

    @Test
    fun loadedStateIsNotFetchedAgainWithoutForce() = runTest {
        val api = FakeCollectionApi().apply {
            bagResult = ApiResult.Success(listOf(bag(55)))
            presetResult = ApiResult.Success(emptyList())
        }
        val repository = repository(api)

        repository.load(force = false)
        repository.load(force = false)

        assertEquals(1, api.bagCalls)
        assertEquals(1, api.presetCalls)
    }

    @Test
    fun partialFailureKeepsPreviousBagsAndSeparateErrors() = runTest {
        val api = FakeCollectionApi().apply {
            bagResult = ApiResult.Success(listOf(bag(55, quantity = 2)))
            presetResult = ApiResult.Success(listOf(preset(7)))
        }
        val repository = repository(api)
        repository.load(force = false)

        api.bagResult = ApiResult.Failure(ApiError(ApiErrorKind.NETWORK, detail = "offline"))
        api.presetResult = ApiResult.Success(listOf(preset(8)))
        repository.load(force = true)

        val state = repository.state.value
        assertEquals(listOf(55), state.bags.map { it.assetId })
        assertEquals(2, state.bags.single().quantity)
        assertEquals(listOf(8), state.presets.map { it.presetId })
        assertEquals(ApiErrorKind.NETWORK, state.bagError?.kind)
        assertNull(state.presetError)
        assertTrue(state.bagsLoaded)
        assertTrue(state.presetsLoaded)
    }

    @Test
    fun authFailureCallsCallbackAndSkipsSecondLeg() = runTest {
        val api = FakeCollectionApi().apply {
            bagResult = ApiResult.Failure(
                ApiError(kind = ApiErrorKind.AUTH, code = 10003, serverMessage = "Invalid token"),
            )
        }
        var authFailures = 0
        val repository = repository(api, onAuthFailure = { authFailures++ })

        repository.load(force = false)

        assertEquals(1, authFailures)
        assertEquals(0, api.presetCalls)
        assertEquals(10003, repository.state.value.bagError?.code)
    }

    @Test
    fun favoriteUpdatesLocalBagOnlyAfterServerSuccess() = runTest {
        val api = FakeCollectionApi().apply {
            bagResult = ApiResult.Success(listOf(bag(55, favorite = 0)))
            presetResult = ApiResult.Success(emptyList())
        }
        val repository = repository(api)
        repository.load(force = false)
        api.favoriteResult = ApiResult.Success(Unit)

        assertTrue(repository.setFavorite(55, true) is ApiResult.Success)
        assertTrue(repository.state.value.bags.single().favorite)

        api.favoriteResult = ApiResult.Failure(ApiError(ApiErrorKind.NETWORK, detail = "offline"))
        val failed = repository.setFavorite(55, false)
        assertTrue(failed is ApiResult.Failure)
        assertTrue(repository.state.value.bags.single().favorite)
    }

    @Test
    fun createUpdateDeletePresetMutateLocalList() = runTest {
        val api = FakeCollectionApi().apply {
            bagResult = ApiResult.Success(emptyList())
            presetResult = ApiResult.Success(emptyList())
            createPresetResult = ApiResult.Success(77)
            updatePresetResult = ApiResult.Success(Unit)
            deletePresetResult = ApiResult.Success(Unit)
        }
        val repository = repository(api)
        repository.load(force = false)

        assertTrue(
            repository.createPreset(
                AppearanceSelection(1, 100, listOf(200, 201)),
            ) is ApiResult.Success,
        )
        val created = repository.state.value.presets.single()
        assertEquals(77, created.presetId)
        assertEquals(1, created.characterAssetId)
        assertEquals(10, created.characterOffsetX)
        assertEquals("角色甲", created.characterAssetName)
        assertEquals(22, created.accessoryMyOffsetX)
        assertEquals(listOf(200, 201), created.emoteAssetIds)

        assertTrue(
            repository.updatePreset(
                77,
                AppearanceSelection(1, 0, listOf(201)),
            ) is ApiResult.Success,
        )
        val updated = repository.state.value.presets.single()
        assertEquals(0, updated.accessoryAssetId)
        assertEquals(listOf(201), updated.emoteAssetIds)
        assertEquals("表情乙", updated.emotes.single().assetName)

        assertTrue(repository.deletePreset(77) is ApiResult.Success)
        assertTrue(repository.state.value.presets.isEmpty())
    }

    /** A stale edit may neither append an eleventh item nor delete an unrelated position. */
    @Test
    fun editRejectsUnknownPresetIdsAndKeepsOrderAtTheLimit() = runTest {
        val ids = (14 downTo 5).toList()
        val api = FakeCollectionApi().apply { presetResult = ApiResult.Success(ids.map(::preset)) }
        val repository = repository(api)
        val selection = AppearanceSelection(1, 100, listOf(201))
        repository.load(force = false)
        assertTrue(repository.updatePreset(4, selection) is ApiResult.Failure)
        assertTrue(repository.deletePreset(4) is ApiResult.Failure)
        assertTrue(repository.updatePreset(5, selection) is ApiResult.Success)
        assertEquals(ids, repository.state.value.presets.map { it.presetId })
        assertEquals(listOf(201), repository.state.value.presets.last().emoteAssetIds)
        assertEquals(listOf("bags", "presets", "update:5"), api.events)
    }

    /** An uncertain POST blocks another add until a successful list read reconciles it. */
    @Test
    fun ambiguousPresetCreateRequiresResyncBeforeAnotherAdd() = runTest {
        val api = FakeCollectionApi().apply { createPresetResult = ApiResult.Failure(ApiError(ApiErrorKind.TIMEOUT)) }
        val repository = repository(api)
        repository.load(force = false)
        val selection = AppearanceSelection(1, 0, emptyList())
        repeat(2) { assertTrue(repository.createPreset(selection) is ApiResult.Failure) }
        assertEquals(1, api.createCalls)
        assertFalse(repository.state.value.canCreatePreset)
        api.presetResult = ApiResult.Success(listOf(preset(12)))
        repository.load(force = true)
        assertTrue(repository.state.value.canCreatePreset)
        assertEquals(12, repository.state.value.presets.single().presetId)
    }

    /** Neither a failed initial read nor a stale plus button may create an eleventh preset. */
    @Test
    fun presetCreationRequiresAValidSnapshotAndFreeSlot() = runTest {
        val api = FakeCollectionApi()
        val repository = repository(api)
        val selection = AppearanceSelection(1, 0, emptyList())
        assertTrue(repository.createPreset(selection) is ApiResult.Failure)
        api.presetResult = ApiResult.Success((1..9).map(::preset))
        repository.load(force = true)
        api.createPresetResult = ApiResult.Success(10)
        assertTrue(repository.createPreset(selection) is ApiResult.Success)
        assertTrue(repository.createPreset(selection) is ApiResult.Failure)
        assertEquals(1, api.createCalls)
        assertEquals((1..10).toList(), repository.state.value.presets.map { it.presetId })
        assertTrue(repository.deletePreset(6) is ApiResult.Success)
        api.presetResult = ApiResult.Failure(ApiError(ApiErrorKind.NETWORK))
        repository.load(force = true)
        assertTrue(repository.createPreset(selection) is ApiResult.Failure)
        assertEquals(1, api.createCalls)
    }

    @Test
    fun missingCreateIdFallsBackToPresetListRead() = runTest {
        val api = FakeCollectionApi().apply {
            bagResult = ApiResult.Success(emptyList())
            presetResult = ApiResult.Success(emptyList())
            createPresetResult = ApiResult.Success(null)
        }
        val repository = repository(api)
        repository.load(force = false)
        api.presetResult = ApiResult.Success(listOf(preset(81)))

        val result = repository.createPreset(AppearanceSelection(1, 0, emptyList()))

        assertTrue(result is ApiResult.Success)
        assertEquals(listOf(81), repository.state.value.presets.map { it.presetId })
        assertEquals(2, api.presetCalls)
    }

    @Test
    fun synthesizeValidatesCountBeforeCallingServer() = runTest {
        val api = FakeCollectionApi()
        val repository = repository(api)

        api.bagResult = ApiResult.Success(listOf(bag(1, 3), bag(2, 2), bag(3, 2), bag(4, 2)))
        repository.load(force = false)
        val tooFew = repository.synthesize(listOf(1, 2, 3, 4), sameLevel = true)
        assertTrue(tooFew is ApiResult.Failure)
        assertEquals("请选择 5 个材料", (tooFew as ApiResult.Failure).error.detail)
        assertEquals(0, api.synthesizeCalls)

        api.synthesizeResult = ApiResult.Success(SynthesisResult(assetId = 900))
        val accepted = repository.synthesize(listOf(1, 1, 2, 3, 4), sameLevel = true)
        assertTrue(accepted is ApiResult.Success)
        assertEquals(listOf(1, 1, 2, 3, 4), api.synthesizeIds)
        assertTrue(api.synthesizeSameLevel)
    }

    /** A valid count must not let a stale selection consume the last copy. */
    @Test
    fun invalidInventoryNeverReachesTheWriteApi() = runTest {
        val api = FakeCollectionApi()
        val repository = repository(api)
        val ids = List(5) { 1 }
        assertTrue(repository.synthesize(ids, true) is ApiResult.Failure)
        api.bagResult = ApiResult.Success(listOf(bag(1, 5), bag(2, 4).copy(rarity = "rare")))
        repository.load(force = true)
        assertTrue(repository.synthesize(ids, true) is ApiResult.Failure)
        assertTrue(repository.synthesize(listOf(1, 1, 2, 2, 2), true) is ApiResult.Failure)
        assertEquals(0, api.synthesizeCalls)
    }

    /** A star set after picking must still prevent the actual request under the write gate. */
    @Test
    fun protectionRechecksLatestStarsBeforeConsumingMaterials() = runTest {
        val api = FakeCollectionApi().apply { bagResult = ApiResult.Success(listOf(bag(1, 6))) }
        val repository = repository(api)
        repository.load(false)
        val ids = List(5) { 1 }
        assertTrue(repository.setFavorite(1, true) is ApiResult.Success)
        val rejected = repository.synthesize(ids, true, protectFavorites = true) as ApiResult.Failure
        assertTrue(rejected.error.displayText().contains("收藏"))
        assertEquals(0, api.synthesizeCalls)
        assertEquals(1, api.bagCalls)
        assertTrue(repository.synthesize(ids, true, protectFavorites = false) is ApiResult.Success)
        assertEquals(1, api.synthesizeCalls)
        assertEquals(ids, api.synthesizeIds)
    }

    /** Even a fully valid batch is no longer actionable for a different signed-in user. */
    @Test
    fun rejectsSynthesisFromAnotherAccount() = runTest {
        val api = FakeCollectionApi().apply { bagResult = ApiResult.Success(listOf(bag(1, 6))) }
        val repository = repository(api)
        repository.load(false)
        assertTrue(repository.synthesize(List(5) { 1 }, true, expectedAccountId = 2) is ApiResult.Failure)
        assertEquals(0, api.synthesizeCalls)
    }

    /** Unknown write outcomes require a read, never a blind second write. */
    @Test
    fun ambiguousSynthesisBlocksReplayUntilInventoryIsKnown() = runTest {
        val api = FakeCollectionApi().apply {
            bagResult = ApiResult.Success(listOf(bag(1, 8)))
            synthesizeResult = ApiResult.Failure(ApiError(ApiErrorKind.TIMEOUT, requestId = "pending"))
        }
        val repository = repository(api)
        repository.load(force = false)
        api.bagResult = ApiResult.Failure(ApiError(ApiErrorKind.NETWORK))
        val ids = List(5) { 1 }
        val first = repository.synthesize(ids, true) as ApiResult.Failure
        assertEquals("pending", first.error.requestId)
        assertEquals(2, api.bagCalls)
        assertEquals(ApiErrorKind.NETWORK, repository.state.value.bagError?.kind)
        assertTrue(repository.synthesize(ids, true) is ApiResult.Failure)
        assertEquals(1, api.synthesizeCalls)
        api.bagResult = ApiResult.Success(listOf(bag(1, 3)))
        repository.refreshBags()
        assertTrue(repository.synthesize(ids, true) is ApiResult.Failure)
        assertEquals(1, api.synthesizeCalls)
        api.bagResult = ApiResult.Success(listOf(bag(1, 6)))
        api.synthesizeResult = ApiResult.Success(SynthesisResult(7))
        repository.refreshBags()
        assertTrue(repository.synthesize(ids, true) is ApiResult.Success)
        assertEquals(2, api.synthesizeCalls)
    }

    /** A lost redemption response should reconcile once without ever replaying the code. */
    @Test
    fun ambiguousRedemptionReconcilesWithoutResubmitting() = runTest {
        val error = ApiError(ApiErrorKind.PARSE, requestId = "malformed")
        val api = FakeCollectionApi().apply {
            bagResult = ApiResult.Success(listOf(bag(42, 2)))
            redeemResult = ApiResult.Failure(error)
        }
        val repository = repository(api)
        assertEquals(ApiResult.Failure(error), repository.redeem("WELCOME"))
        assertEquals(1, api.redeemCalls)
        assertEquals(1, api.bagCalls)
        assertEquals(42, repository.state.value.bags.single().assetId)
        assertFalse(repository.state.value.inventoryPending)
    }

    /** Definitive rejections keep the server error without a speculative read. */
    @Test
    fun businessRejectionDoesNotTriggerInventoryRecovery() = runTest {
        val error = ApiError(ApiErrorKind.BUSINESS, code = 123, serverMessage = "拒绝")
        val api = FakeCollectionApi().apply {
            bagResult = ApiResult.Success(listOf(bag(1, 6)))
            synthesizeResult = ApiResult.Failure(error)
        }
        val repository = repository(api)
        repository.load(force = false)
        assertEquals(ApiResult.Failure(error), repository.synthesize(List(5) { 1 }, true))
        assertEquals(1, api.synthesizeCalls)
        assertEquals(1, api.bagCalls)
    }

    @Test
    fun resetDropsAccountRowsAndAllowsFreshLoad() = runTest {
        val api = FakeCollectionApi().apply {
            bagResult = ApiResult.Success(listOf(bag(55)))
            presetResult = ApiResult.Success(listOf(preset(7)))
        }
        val repository = repository(api)
        repository.load(force = false)

        repository.reset()

        assertTrue(repository.state.value.bags.isEmpty())
        assertTrue(repository.state.value.presets.isEmpty())
        assertFalse(repository.state.value.bagsLoaded)
        assertFalse(repository.state.value.presetsLoaded)
        assertFalse(repository.state.value.attempted)

        api.bagResult = ApiResult.Success(listOf(bag(66)))
        api.presetResult = ApiResult.Success(emptyList())
        repository.load(force = false)

        assertEquals(listOf(66), repository.state.value.bags.map { it.assetId })
        assertEquals(2, api.bagCalls)
        assertEquals(2, api.presetCalls)
    }

    @Test
    fun redeemTrimsCodeAndRejectsBlank() = runTest {
        val api = FakeCollectionApi()
        val repository = repository(api)

        val blank = repository.redeem("   ")
        assertTrue(blank is ApiResult.Failure)
        assertEquals(0, api.redeemCalls)

        repository.redeem("  WELCOME  ")
        assertEquals("WELCOME", api.redeemCode)
    }

    private fun repository(
        api: FakeCollectionApi,
        onAuthFailure: suspend () -> Unit = {},
    ): CollectionRepository = CollectionRepository(
        api = api,
        writeGate = WriteGate(),
        profileProvider = { profile },
        onAuthFailure = onAuthFailure,
        catalogProvider = { Catalog(fetchedAtEpochMs = 1L, assetsHost = "https://cdn.example") },
        ioDispatcher = UnconfinedTestDispatcher(),
    )

    private fun bag(
        id: Int,
        quantity: Int = 1,
        favorite: Int = 0,
    ): BagAsset = BagAsset(
        assetId = id,
        assetType = "emote",
        assetName = "物品$id",
        quantity = quantity,
        rarity = "common",
        isCollect = favorite,
        roleId = "10",
    )

    private fun preset(id: Int): PresetEntry = PresetEntry(
        presetId = id,
        characterAssetId = 1,
        characterAssetName = "角色甲",
        emotes = listOf(PresetEmote(assetId = 200)),
    )

    private class FakeCollectionApi : CollectionApi {
        var bagResult: ApiResult<List<BagAsset>> = ApiResult.Success(emptyList())
        var presetResult: ApiResult<List<PresetEntry>> = ApiResult.Success(emptyList())
        var favoriteResult: ApiResult<Unit> = ApiResult.Success(Unit)
        var createPresetResult: ApiResult<Int?> = ApiResult.Success(1)
        var updatePresetResult: ApiResult<Unit> = ApiResult.Success(Unit)
        var deletePresetResult: ApiResult<Unit> = ApiResult.Success(Unit)
        var synthesizeResult: ApiResult<SynthesisResult> = ApiResult.Success(SynthesisResult(1))
        var redeemResult: ApiResult<Unit> = ApiResult.Success(Unit)

        var bagCalls = 0
        var presetCalls = 0
        var createCalls = 0
        var synthesizeCalls = 0
        var redeemCalls = 0
        var synthesizeIds: List<Int> = emptyList()
        var synthesizeSameLevel = false
        var redeemCode = ""
        val events = mutableListOf<String>()

        override suspend fun listBags(): ApiResult<List<BagAsset>> {
            bagCalls++
            events += "bags"
            return bagResult
        }

        override suspend fun listPresets(): ApiResult<List<PresetEntry>> {
            presetCalls++
            events += "presets"
            return presetResult
        }

        override suspend fun setFavorite(assetId: Int, favorite: Boolean): ApiResult<Unit> = favoriteResult

        override suspend fun createPreset(selection: AppearanceSelection): ApiResult<Int?> {
            createCalls++
            return createPresetResult
        }

        override suspend fun updatePreset(presetId: Int, selection: AppearanceSelection): ApiResult<Unit> {
            events += "update:$presetId"
            return updatePresetResult
        }

        override suspend fun deletePreset(presetId: Int): ApiResult<Unit> {
            events += "delete:$presetId"
            return deletePresetResult
        }

        override suspend fun synthesize(assetIds: List<Int>, sameLevel: Boolean): ApiResult<SynthesisResult> {
            synthesizeCalls++
            synthesizeIds = assetIds
            synthesizeSameLevel = sameLevel
            return synthesizeResult
        }

        override suspend fun redeem(code: String): ApiResult<Unit> {
            redeemCalls++
            redeemCode = code
            return redeemResult
        }
    }
}
