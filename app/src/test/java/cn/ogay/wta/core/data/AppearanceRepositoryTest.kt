package cn.ogay.wta.core.data

import cn.ogay.wta.core.model.AppearanceSelection
import cn.ogay.wta.core.model.AppearanceSlot
import cn.ogay.wta.core.model.Artwork
import cn.ogay.wta.core.model.AssetType
import cn.ogay.wta.core.model.Catalog
import cn.ogay.wta.core.model.CatalogIndex
import cn.ogay.wta.core.model.CatalogItem
import cn.ogay.wta.core.model.PresetEmote
import cn.ogay.wta.core.model.PresetEntry
import cn.ogay.wta.core.model.Rarity
import cn.ogay.wta.core.model.UserProfile
import cn.ogay.wta.core.network.ApiError
import cn.ogay.wta.core.network.ApiErrorKind
import cn.ogay.wta.core.network.ApiResult
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AppearanceRepositoryTest {
    /** Each write rechecks the current catalog, but the same snapshot only needs one index. */
    @Test
    fun repeatedWriteChecksReuseOneIndex() = runTest {
        val (session, _, _) = signedInSession(profile())
        val api = FakeAppearanceApi()
        val repository = repository(session, api)
        val indexes = mutableListOf<CatalogIndex>()
        repeat(32) {
            val result = repository.replaceOutfit(AppearanceSelection(1, 0, emptyList())) { _, index ->
                indexes += requireNotNull(index)
                false
            }
            assertTrue(result is ApiResult.Failure)
        }
        assertTrue(api.selections.isEmpty())
        assertEquals(32, indexes.size)
        assertEquals(1, indexes.distinct().size)
    }

    private val catalog = Catalog(
        fetchedAtEpochMs = 1L,
        assetsHost = "https://cdn.example",
        characters = listOf(
            item(1, AssetType.CHARACTER_SKIN, "角色甲", roleId = 10),
            item(2, AssetType.CHARACTER_SKIN, "角色乙", roleId = 20),
        ),
        accessories = listOf(
            item(100, AssetType.ACCESSORY, "配件一", roleId = 0),
            item(101, AssetType.ACCESSORY, "配件二", roleId = 0),
        ),
        emotes = listOf(
            item(200, AssetType.EMOTE, "通用表情", roleId = 0),
            item(201, AssetType.EMOTE, "甲表情一", roleId = 10),
            item(202, AssetType.EMOTE, "乙表情", roleId = 20),
            item(203, AssetType.EMOTE, "甲表情二", roleId = 10),
            item(204, AssetType.EMOTE, "甲表情三", roleId = 10),
            item(205, AssetType.EMOTE, "甲表情四", roleId = 10),
            item(206, AssetType.EMOTE, "甲表情五", roleId = 10),
        ),
    )

    @Test
    fun setCharacterFiltersEmotesAndReplacesProfileFromResponse() = runTest {
        val current = profile(emotes = listOf(201, 200, 203))
        val (session, auth, _) = signedInSession(current)
        val updated = profile(
            characterId = 2,
            emotes = listOf(200),
            name = "角色乙",
        )
        val api = FakeAppearanceApi(ApiResult.Success(updated))
        val repository = repository(session, api)

        val result = repository.setCharacter(2)

        assertTrue(result is ApiResult.Success)
        val selection = api.selections.single()
        assertEquals(2, selection.characterAssetId)
        assertEquals(100, selection.accessoryAssetId)
        assertEquals(listOf(200), selection.emoteAssetIds)
        assertEquals(updated, session.profile.value)
        assertEquals(1, auth.fetchCalls)
    }

    @Test
    fun setCharacterWithoutCatalogClearsEmotes() = runTest {
        val (session, _, _) = signedInSession(profile(emotes = listOf(201, 200)))
        val api = FakeAppearanceApi()
        val repository = repository(session, api, catalog = null)

        repository.setCharacter(2)

        assertTrue(api.selections.single().emoteAssetIds.isEmpty())
    }

    /** Do not remove the new accessory using a dialog still showing its predecessor. */
    @Test
    fun removingAnOutdatedAccessoryDoesNotSendAWrite() = runTest {
        val (session, _, _) = signedInSession(profile())
        val api = FakeAppearanceApi()
        assertTrue(repository(session, api).setAccessory(0, expectedId = 101) is ApiResult.Failure)
        assertTrue(api.selections.isEmpty())
        assertEquals(100, session.profile.value?.accessory?.id)
    }

    /** A drop swaps exactly two existing asset IDs and preserves the rest of the outfit. */
    @Test
    fun dragSwapsOnlyTheTwoEquippedEmotes() = runTest {
        val (session, _, _) = signedInSession(profile())
        val updated = profile(emotes = listOf(203, 200, 201))
        val api = FakeAppearanceApi(ApiResult.Success(updated))
        val repository = repository(session, api)
        assertTrue(repository.swapEmotes(201, 203) is ApiResult.Success)
        assertEquals(AppearanceSelection(1, 100, listOf(203, 200, 201)), api.selections.single())
        assertEquals(updated, session.profile.value)
    }

    /** A late drop or remove must not add a missing emote or send a no-op write. */
    @Test
    fun staleRackActionsAreRejectedBeforePut() = runTest {
        val (session, _, _) = signedInSession(profile())
        val api = FakeAppearanceApi()
        val repository = repository(session, api)
        assertTrue(repository.swapEmotes(201, 201) is ApiResult.Failure)
        assertTrue(repository.swapEmotes(201, 204) is ApiResult.Failure)
        assertTrue(repository.toggleEmote(204, expectedEquipped = true) is ApiResult.Failure)
        assertTrue(repository.toggleEmote(201, expectedEquipped = false) is ApiResult.Failure)
        assertTrue(api.selections.isEmpty())
    }

    /** The visible order remains the server's last confirmed order on a failed write. */
    @Test
    fun failedSwapDoesNotPublishAnOptimisticProfile() = runTest {
        val initial = profile()
        val (session, _, _) = signedInSession(initial)
        val api = FakeAppearanceApi(ApiResult.Failure(ApiError(ApiErrorKind.NETWORK)))
        assertTrue(repository(session, api).swapEmotes(201, 200) is ApiResult.Failure)
        assertEquals(initial, session.profile.value)
        assertEquals(listOf(200, 201, 203), api.selections.single().emoteAssetIds)
    }

    @Test
    fun toggleEmoteRejectsEmoteFromAnotherRole() = runTest {
        val (session, _, _) = signedInSession(profile())
        val api = FakeAppearanceApi()
        val repository = repository(session, api)

        val result = repository.toggleEmote(202)

        val error = (result as ApiResult.Failure).error
        assertEquals(ApiErrorKind.VALIDATION, error.kind)
        assertEquals("当前角色无法使用这个表情", error.detail)
        assertTrue(api.selections.isEmpty())
    }

    /** A full rack must not silently evict slot one, but removal stays available. */
    @Test
    fun fullRackRejectsAnotherEmoteWithoutWriting() = runTest {
        val initial = profile(emotes = listOf(200, 201, 203, 204, 205))
        val (session, _, _) = signedInSession(initial)
        val api = FakeAppearanceApi()
        val repository = repository(session, api)
        val result = repository.toggleEmote(206)
        assertTrue(result is ApiResult.Failure)
        assertTrue((result as ApiResult.Failure).error.displayText().contains("5"))
        assertTrue(api.selections.isEmpty())
        assertEquals(initial, session.profile.value)
        assertTrue(repository.toggleEmote(203) is ApiResult.Success)
        assertEquals(listOf(200, 201, 204, 205), api.selections.single().emoteAssetIds)
    }

    @Test
    fun toggleEmoteRemovesEquippedEmote() = runTest {
        val (session, _, _) = signedInSession(profile(emotes = listOf(201, 200, 203)))
        val api = FakeAppearanceApi()
        val repository = repository(session, api)

        repository.toggleEmote(201)

        assertEquals(listOf(200, 203), api.selections.single().emoteAssetIds)
    }

    @Test
    fun applyPresetFiltersEmotesForPresetCharacter() = runTest {
        val (session, _, _) = signedInSession(profile())
        val api = FakeAppearanceApi()
        val repository = repository(session, api)
        val preset = PresetEntry(
            presetId = 5,
            characterAssetId = 2,
            accessoryAssetId = 101,
            emotes = listOf(
                PresetEmote(assetId = 201),
                PresetEmote(assetId = 200),
                PresetEmote(assetId = 202),
            ),
        )

        repository.applyPreset(preset)

        val selection = api.selections.single()
        assertEquals(2, selection.characterAssetId)
        assertEquals(101, selection.accessoryAssetId)
        assertEquals(listOf(200, 202), selection.emoteAssetIds)
    }

    @Test
    fun replaceOutfitSendsValidatedSelection() = runTest {
        val (session, _, _) = signedInSession(profile())
        val api = FakeAppearanceApi()
        val repository = repository(session, api)
        val selection = AppearanceSelection(
            characterAssetId = 2,
            accessoryAssetId = 101,
            emoteAssetIds = listOf(200, 202),
        )

        repository.replaceOutfit(selection)

        assertEquals(selection, api.selections.single())
    }

    @Test
    fun replaceOutfitRejectsSixEmotesBeforeCallingTheApi() = runTest {
        val (session, _, _) = signedInSession(profile())
        val api = FakeAppearanceApi()
        val repository = repository(session, api)

        val result = repository.replaceOutfit(
            AppearanceSelection(
                characterAssetId = 1,
                accessoryAssetId = 0,
                emoteAssetIds = listOf(1, 2, 3, 4, 5, 6),
            ),
        )

        assertTrue(result is ApiResult.Failure)
        assertTrue(api.selections.isEmpty())
    }

    @Test
    fun businessErrorKeepsServerMessageAndCurrentProfile() = runTest {
        val current = profile()
        val (session, _, holder) = signedInSession(current)
        val error = ApiError(
            kind = ApiErrorKind.BUSINESS,
            code = 20017,
            serverMessage = "当前角色无法使用这个表情",
            requestId = "rid-17",
        )
        val api = FakeAppearanceApi(ApiResult.Failure(error))
        val repository = repository(session, api)

        val result = repository.setAccessory(101)

        assertEquals(error, (result as ApiResult.Failure).error)
        assertEquals(current, session.profile.value)
        assertTrue(session.state.value is SessionState.SignedIn)
        assertTrue(holder.token() != null)
    }

    @Test
    fun authFailureInvalidatesSession() = runTest {
        val (session, _, holder) = signedInSession(profile())
        val api = FakeAppearanceApi(
            ApiResult.Failure(
                ApiError(kind = ApiErrorKind.AUTH, code = 10003, serverMessage = "Invalid token"),
            ),
        )
        val repository = repository(session, api)

        repository.setAccessory(101)

        assertEquals(SessionState.SignedOut, session.state.value)
        assertNull(session.profile.value)
        assertNull(holder.token())
    }

    private fun repository(
        session: SessionManager,
        api: FakeAppearanceApi,
        catalog: Catalog? = this.catalog,
    ): AppearanceRepository = AppearanceRepository(
        api = api,
        sessionManager = session,
        catalogProvider = { catalog },
        writeGate = WriteGate(),
        ioDispatcher = UnconfinedTestDispatcher(),
    )

    private suspend fun signedInSession(
        profile: UserProfile,
    ): Triple<SessionManager, FakeAuthApi, SessionTokenHolder> {
        val auth = FakeAuthApi(profile)
        val holder = SessionTokenHolder()
        val manager = SessionManager(FakeStore(), auth, holder)
        assertTrue(manager.signInWithUid(123456789, 123456) is ApiResult.Success)
        return Triple(manager, auth, holder)
    }

    private fun profile(
        characterId: Int = 1,
        emotes: List<Int> = listOf(201, 200, 203),
        name: String = "角色甲",
    ): UserProfile = UserProfile(
        id = 1,
        cuid = "cuid",
        nickname = "tester",
        playerId = "123456789",
        character = AppearanceSlot(id = characterId, name = name),
        accessory = AppearanceSlot(id = 100, name = "配件一"),
        emote = emotes.map { AppearanceSlot(id = it, name = "表情$it") },
    )

    private fun item(
        id: Int,
        type: AssetType,
        name: String,
        roleId: Int,
    ): CatalogItem = CatalogItem(
        assetId = id,
        type = type,
        displayName = name,
        roleId = roleId,
        rarity = Rarity.COMMON,
        image = Artwork(url = "https://cdn.example/$id.png"),
    )

    private class FakeAppearanceApi(
        var result: ApiResult<UserProfile> = ApiResult.Success(
            UserProfile(id = 1, nickname = "tester", playerId = "123456789"),
        ),
    ) : AppearanceApi {
        val selections = mutableListOf<AppearanceSelection>()

        override suspend fun update(selection: AppearanceSelection): ApiResult<UserProfile> {
            selections += selection
            return result
        }
    }

    private class FakeStore : SessionStore {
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
}
