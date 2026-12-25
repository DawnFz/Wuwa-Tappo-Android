package cn.ogay.wta.core.data

import cn.ogay.wta.core.model.AppearanceSelection
import cn.ogay.wta.core.network.ApiClient
import cn.ogay.wta.core.network.ApiErrorKind
import cn.ogay.wta.core.network.ApiResult
import cn.ogay.wta.core.network.ClientHeaderOptions
import cn.ogay.wta.core.network.HeaderInterceptor
import cn.ogay.wta.core.network.OkHttpTransport
import cn.ogay.wta.core.network.RetryPolicy
import cn.ogay.wta.core.network.Sleeper
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class KuroCollectionApiTest {
    private lateinit var server: MockWebServer
    private lateinit var api: KuroCollectionApi
    private val json = Json { isLenient = true; ignoreUnknownKeys = true }

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        val tokenHolder = SessionTokenHolder().apply { set("session-token") }
        val client = OkHttpClient.Builder()
            .addInterceptor(
                HeaderInterceptor(
                    options = ClientHeaderOptions(apiOrigin = server.url("/")),
                    tokenProvider = tokenHolder,
                ),
            )
            .build()
        val apiClient = ApiClient(
            baseUrl = server.url("/").toString(),
            transport = OkHttpTransport(client),
            json = json,
            retryPolicy = RetryPolicy(),
            sleeper = Sleeper { },
        )
        api = KuroCollectionApi(apiClient)
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun listBagsUsesPostAndParsesTolerantFields() = runTest {
        server.enqueue(
            jsonResponse(
                """
                {"code":0,"message":"Success","data":[
                  {"asset_id":101,"asset_type":"character_skin","asset_name":"甲","quantity":2,
                   "rarity":"rare","is_collect":1,"role_id":"10","series_name":"系列","star_level":4},
                  {"asset_id":"102","asset_type":"emote","asset_name":"乙","quantity":"3",
                   "rarity":"common","is_collect":false,"role_id":0}
                ]}
                """.trimIndent(),
            ),
        )

        val result = api.listBags()

        val bags = (result as ApiResult.Success).value
        assertEquals(2, bags.size)
        assertEquals(101, bags[0].assetId)
        assertTrue(bags[0].favorite)
        assertEquals(10, bags[0].roleIdValue)
        assertEquals(2, bags[0].quantity)
        assertEquals(102, bags[1].assetId)
        assertFalse(bags[1].favorite)
        assertEquals(3, bags[1].quantity)
        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/api/frontend/bags/list", request.path)
        assertEquals("Bearer session-token", request.getHeader("Authorization"))
        assertEquals("{}", request.body.readUtf8())
    }

    @Test
    fun listPresetsUsesGetAndParsesObjectsAndPrimitiveEmotes() = runTest {
        server.enqueue(
            jsonResponse(
                """
                {"code":0,"message":"Success","data":[{
                  "preset_id":"77","character_asset_id":"1","character_asset_name":"角色甲",
                  "character_offset_x":1,"character_offset_y":2,"character_my_offset_x":3,"character_my_offset_y":4,
                  "accessory_asset_id":100,"accessory_asset_name":"配件",
                  "accessory_offset_x":5,"accessory_offset_y":6,"accessory_my_offset_x":7,"accessory_my_offset_y":8,
                  "emotes":[{"asset_id":"200","asset_name":"表情甲","x":9,"y":10,"my_x":11,"my_y":12},
                            {"id":201,"asset_name":"表情乙"},202]
                }]}
                """.trimIndent(),
            ),
        )

        val result = api.listPresets()

        val preset = (result as ApiResult.Success).value.single()
        assertEquals(77, preset.presetId)
        assertEquals(1, preset.characterAssetId)
        assertEquals("角色甲", preset.characterAssetName)
        assertEquals(4, preset.characterMyOffsetY)
        assertEquals(100, preset.accessoryAssetId)
        assertEquals(8, preset.accessoryMyOffsetY)
        assertEquals(listOf(200, 201, 202), preset.emoteAssetIds)
        assertEquals(11, preset.emotes.first().myX)
        val request = server.takeRequest()
        assertEquals("GET", request.method)
        assertEquals("/api/frontend/presets", request.path)
        assertEquals("Bearer session-token", request.getHeader("Authorization"))
    }

    /** Client-side grid limits must not truncate the protocol or replace non-sequential ids. */
    @Test
    fun presetResponseRetainsAllIdsAndTheirServerOrder() = runTest {
        val ids = (41 downTo 31).toList()
        val data = ids.joinToString { """{"preset_id":$it,"character_asset_id":1}""" }
        server.enqueue(jsonResponse("""{"code":0,"data":[$data]}"""))
        val presets = (api.listPresets() as ApiResult.Success).value
        assertEquals(ids, presets.map { it.presetId })
    }

    @Test
    fun presetCreateUpdateDeleteUseExpectedMethodsAndBodies() = runTest {
        listOf(
            """{"code":0,"message":"Success","data":{"preset_id":77}}""",
            """{"code":0,"message":"Success","data":null}""",
            """{"code":0,"message":"Success","data":null}""",
        ).forEach { server.enqueue(jsonResponse(it)) }
        val selection = AppearanceSelection(
            characterAssetId = 1,
            accessoryAssetId = 100,
            emoteAssetIds = listOf(200, 201),
        )

        val created = api.createPreset(selection)
        assertTrue(created is ApiResult.Success)
        assertEquals(77, (created as ApiResult.Success).value)
        assertTrue(api.updatePreset(77, selection) is ApiResult.Success)
        assertTrue(api.deletePreset(77) is ApiResult.Success)

        val create = server.takeRequest()
        assertEquals("POST", create.method)
        assertEquals("/api/frontend/presets", create.path)
        val createBody = json.parseToJsonElement(create.body.readUtf8()).jsonObject
        assertNull(createBody["preset_id"])
        assertEquals(1, createBody["character_asset_id"]?.jsonPrimitive?.int)
        assertEquals(100, createBody["accessory_asset_id"]?.jsonPrimitive?.int)
        assertEquals(
            listOf(200, 201),
            createBody["emote_asset_ids"]!!.jsonArray.map { it.jsonPrimitive.int },
        )

        val update = server.takeRequest()
        assertEquals("PUT", update.method)
        assertEquals("/api/frontend/presets", update.path)
        val updateBody = json.parseToJsonElement(update.body.readUtf8()).jsonObject
        assertEquals(77, updateBody["preset_id"]?.jsonPrimitive?.int)

        val delete = server.takeRequest()
        assertEquals("DELETE", delete.method)
        assertEquals("/api/frontend/presets", delete.path)
        val deleteBody = json.parseToJsonElement(delete.body.readUtf8()).jsonObject
        assertEquals(77, deleteBody["preset_id"]?.jsonPrimitive?.int)
    }

    @Test
    fun favoriteSynthesisAndRedeemUseExpectedRoutes() = runTest {
        listOf(
            """{"code":0,"message":"Success","data":null}""",
            """{"code":0,"message":"Success","data":null}""",
            """{"code":0,"message":"Success","data":{"asset_id":900}}""",
            """{"code":0,"message":"Success","data":{"asset_id":901,"quantity":1}}""",
            """{"code":0,"message":"Success","data":null}""",
        ).forEach { server.enqueue(jsonResponse(it)) }

        assertTrue(api.setFavorite(101, true) is ApiResult.Success)
        assertTrue(api.setFavorite(101, false) is ApiResult.Success)
        val same = api.synthesize(listOf(1, 1, 2, 3, 4), sameLevel = true)
        assertEquals(900, (same as ApiResult.Success).value.assetId)
        val upgrade = api.synthesize(listOf(1, 1, 2, 2, 3, 3, 4, 4, 5, 6), sameLevel = false)
        assertEquals(901, (upgrade as ApiResult.Success).value.assetId)
        assertTrue(api.redeem("WELCOME") is ApiResult.Success)

        val favorite = server.takeRequest()
        assertEquals("POST", favorite.method)
        assertEquals("/api/frontend/assets/favorites", favorite.path)
        assertEquals(101, json.parseToJsonElement(favorite.body.readUtf8()).jsonObject["asset_id"]?.jsonPrimitive?.int)
        val cancel = server.takeRequest()
        assertEquals("/api/frontend/assets/favorites/cancel", cancel.path)
        val sameRequest = server.takeRequest()
        assertEquals("/api/frontend/assets/synthesis/same-level", sameRequest.path)
        assertEquals(
            listOf(1, 1, 2, 3, 4),
            json.parseToJsonElement(sameRequest.body.readUtf8()).jsonObject["asset_ids"]!!
                .jsonArray.map { it.jsonPrimitive.int },
        )
        val upgradeRequest = server.takeRequest()
        assertEquals("/api/frontend/assets/synthesis", upgradeRequest.path)
        assertEquals(
            10,
            json.parseToJsonElement(upgradeRequest.body.readUtf8()).jsonObject["asset_ids"]!!
                .jsonArray.size,
        )
        val redeem = server.takeRequest()
        assertEquals("POST", redeem.method)
        assertEquals("/api/frontend/redeems/use", redeem.path)
        assertEquals("WELCOME", json.parseToJsonElement(redeem.body.readUtf8()).jsonObject["code"]?.jsonPrimitive?.content)
    }

    /** Accept a textual alternate rarity without overriding known rarity. */
    @Test
    fun synthesisUnderstandsAlternateRarityWithoutChangingTheRequest() = runTest {
        val samples = listOf(
            """{"asset_id":20,"rarity_type":"epic"}""" to "epic",
            """{"asset_id":20,"rarity":" ","rarity_type":"rare"}""" to "rare",
            """{"asset_id":20,"rarity":"common","rarity_type":"epic"}""" to "common",
            """{"asset_id":20,"rarity":"unknown","rarity_type":"uncommon"}""" to "uncommon",
            """{"asset_id":20,"rarity_type":3}""" to null,
        )
        for ((data, expected) in samples) {
            server.enqueue(jsonResponse("""{"code":0,"data":$data}"""))
            val reward = (api.synthesize(List(5) { 1 }, true) as ApiResult.Success).value
            assertEquals(expected, reward.rarity)
            assertEquals("/api/frontend/assets/synthesis/same-level", server.takeRequest().path)
        }
    }

    @Test
    fun businessFailureKeepsServerFields() = runTest {
        server.enqueue(
            jsonResponse(
                """{"code":30002,"message":"Preset does not exist","request_id":"rid-9"}""",
            ),
        )

        val result = api.listPresets()

        val error = (result as ApiResult.Failure).error
        assertEquals(ApiErrorKind.BUSINESS, error.kind)
        assertEquals(30002, error.code)
        assertEquals("Preset does not exist", error.serverMessage)
        assertEquals("rid-9", error.requestId)
    }

    private fun jsonResponse(body: String, responseCode: Int = 200): MockResponse =
        MockResponse()
            .setResponseCode(responseCode)
            .setHeader("Content-Type", "application/json")
            .setBody(body)
}
