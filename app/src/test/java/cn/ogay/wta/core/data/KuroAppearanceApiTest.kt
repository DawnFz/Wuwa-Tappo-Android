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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class KuroAppearanceApiTest {
    private lateinit var server: MockWebServer
    private lateinit var api: KuroAppearanceApi
    private val json = Json { isLenient = true; ignoreUnknownKeys = true; coerceInputValues = true }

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
        api = KuroAppearanceApi(apiClient, json)
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun updateUsesPutAndDecodesReturnedProfile() = runTest {
        server.enqueue(jsonResponse(PROFILE_ENVELOPE))

        val result = api.update(
            AppearanceSelection(
                characterAssetId = 2,
                accessoryAssetId = 9,
                emoteAssetIds = listOf(5, 6),
            ),
        )

        val profile = (result as ApiResult.Success).value
        assertEquals("tester", profile.nickname)
        assertEquals(2, profile.character?.id)
        assertEquals(9, profile.accessory?.id)
        assertEquals(listOf(5, 6), profile.emote.map { it.id })
        val request = server.takeRequest()
        assertEquals("PUT", request.method)
        assertEquals("/api/frontend/user/me/appearance", request.path)
        assertEquals("Bearer session-token", request.getHeader("Authorization"))
        val body = json.parseToJsonElement(request.body.readUtf8()).jsonObject
        assertEquals(2, body["character_asset_id"]?.jsonPrimitive?.int)
        assertEquals(9, body["accessory_asset_id"]?.jsonPrimitive?.int)
        assertEquals(
            listOf(5, 6),
            body["emote_asset_ids"]!!.jsonArray.map { it.jsonPrimitive.int },
        )
    }

    @Test
    fun appearanceBusinessFailureKeepsCodeMessageAndRequestId() = runTest {
        server.enqueue(
            jsonResponse(
                """{"code":20017,"message":"当前角色无法使用这个表情","request_id":"rid-17"}""",
            ),
        )

        val result = api.update(
            AppearanceSelection(characterAssetId = 2, accessoryAssetId = 0, emoteAssetIds = listOf(200)),
        )

        val error = (result as ApiResult.Failure).error
        assertEquals(ApiErrorKind.BUSINESS, error.kind)
        assertEquals(20017, error.code)
        assertEquals("当前角色无法使用这个表情", error.serverMessage)
        assertEquals("rid-17", error.requestId)
        assertTrue(error.displayText().contains("20017"))
        assertTrue(error.displayText().contains("当前角色无法使用这个表情"))
    }

    private fun jsonResponse(body: String): MockResponse =
        MockResponse()
            .setResponseCode(200)
            .setHeader("Content-Type", "application/json")
            .setBody(body)

    private companion object {
        const val PROFILE_ENVELOPE = """
            {
              "code": 0,
              "message": "Success",
              "data": {
                "id": 1,
                "cuid": "cuid",
                "nickname": "tester",
                "player_id": "123456789",
                "role_id": "1407",
                "room_no": "",
                "character": {"id": 2, "name": "角色", "x": 1, "y": 2, "my_x": 3, "my_y": 4},
                "accessory": {"id": 9, "name": "配件", "x": 0, "y": 0, "my_x": 0, "my_y": 0},
                "emote": [
                  {"id": 5, "name": "表情一", "x": 0, "y": 0, "my_x": 0, "my_y": 0},
                  {"id": 6, "name": "表情二", "x": 0, "y": 0, "my_x": 0, "my_y": 0}
                ]
              }
            }
        """
    }
}
