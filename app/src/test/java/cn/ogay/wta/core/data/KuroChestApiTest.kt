package cn.ogay.wta.core.data

import cn.ogay.wta.core.model.ApiCodes
import cn.ogay.wta.core.model.ChestPlace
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
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class KuroChestApiTest {
    private lateinit var server: MockWebServer
    private lateinit var api: KuroChestApi
    private val json = Json { isLenient = true; ignoreUnknownKeys = true }

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        val tokenHolder = SessionTokenHolder().apply { set("chest-token") }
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
        api = KuroChestApi(apiClient)
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun openChestPostsPlaceAndGrossClickNumWithSessionToken() = runTest {
        server.enqueue(
            jsonResponse(
                """
                {"code":0,"message":"Success","data":{
                  "asset_id":205,
                  "asset_name":"星辉配件",
                  "asset_type":"accessory",
                  "rarity_type":"rare",
                  "click_consume":1000,
                  "left_next_time":1700001800000,
                  "right_next_time":"1700000000000"
                }}
                """.trimIndent(),
            ),
        )

        val result = api.openChest(ChestPlace.LEFT, 4_567L)

        val value = (result as ApiResult.Success).value
        assertEquals(ChestPlace.LEFT, value.place)
        assertEquals(205, value.assetId)
        assertEquals("星辉配件", value.assetName)
        assertEquals("accessory", value.assetType)
        assertEquals("rare", value.rarity)
        assertEquals(1_000L, value.clickConsume)
        assertEquals(1_700_001_800_000L, value.leftNextTimeMs)
        assertEquals(1_700_000_000_000L, value.rightNextTimeMs)

        val req = server.takeRequest()
        assertEquals("POST", req.method)
        assertEquals("/api/frontend/chests/open", req.path)
        assertEquals("Bearer chest-token", req.getHeader("Authorization"))
        val body = json.parseToJsonElement(req.body.readUtf8()).jsonObject
        assertEquals("left", body["place"]?.jsonPrimitive?.content)
        assertEquals(4_567L, body["click_num"]?.jsonPrimitive?.long)
    }

    @Test
    fun openChestRejectsInvalidAssetIdOrClickConsume() = runTest {
        server.enqueue(jsonResponse("""{"code":0,"data":{"asset_id":0,"click_consume":1000}}"""))
        val badId = api.openChest(ChestPlace.RIGHT, 2_000L) as ApiResult.Failure
        assertEquals(ApiErrorKind.PARSE, badId.error.kind)

        server.enqueue(jsonResponse("""{"code":0,"data":{"asset_id":12,"click_consume":0}}"""))
        val badConsume = api.openChest(ChestPlace.RIGHT, 2_000L) as ApiResult.Failure
        assertEquals(ApiErrorKind.PARSE, badConsume.error.kind)
    }

    @Test
    fun openChestPreservesBusinessErrorWithoutRetrying() = runTest {
        server.enqueue(jsonResponse("""{"code":70006,"message":"cooldown","request_id":"req-chest"}"""))

        val failure = api.openChest(ChestPlace.LEFT, 2_000L) as ApiResult.Failure
        assertEquals(ApiErrorKind.BUSINESS, failure.error.kind)
        assertEquals(ApiCodes.CHEST_COOLDOWN, failure.error.code)
        assertEquals("cooldown", failure.error.serverMessage)
        assertEquals("req-chest", failure.error.requestId)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun openChestAcceptsFallbackRarityAndMissingNextTimes() = runTest {
        server.enqueue(
            jsonResponse(
                """{"code":200,"data":{"asset_id":"88","asset_type":"emote","rarity":"epic","click_consume":"1000"}}""",
            ),
        )
        val value = (api.openChest(ChestPlace.RIGHT, 1_500L) as ApiResult.Success).value
        assertEquals(88, value.assetId)
        assertEquals("epic", value.rarity)
        assertNull(value.leftNextTimeMs)
        assertNull(value.rightNextTimeMs)
        assertTrue(value.clickConsume == 1_000L)
    }

    private fun jsonResponse(body: String): MockResponse = MockResponse()
        .setResponseCode(200)
        .setHeader("Content-Type", "application/json")
        .setBody(body)
}
