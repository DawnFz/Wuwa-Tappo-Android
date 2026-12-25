package cn.ogay.wta.core.data

import cn.ogay.wta.core.network.ApiClient
import cn.ogay.wta.core.network.ApiErrorKind
import cn.ogay.wta.core.network.ApiResult
import cn.ogay.wta.core.network.ClientHeaderOptions
import cn.ogay.wta.core.network.HeaderInterceptor
import cn.ogay.wta.core.network.OkHttpTransport
import cn.ogay.wta.core.network.PublicJsonClient
import cn.ogay.wta.core.network.RetryPolicy
import cn.ogay.wta.core.network.Sleeper
import cn.ogay.wta.core.network.TokenProvider
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class KuroCatalogRemoteSourceTest {
    private lateinit var server: MockWebServer

    private val json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
        isLenient = true
    }

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun loadsChainInOrderWithoutAuthorization() = runTest {
        val host = server.url("/").toString().removeSuffix("/")
        server.enqueue(
            jsonResponse(
                """{"code":0,"message":"Success","data":{"assets_host":"$host"}}""",
            ),
        )
        server.enqueue(
            jsonResponse("""{"url":"$host/app/asset.json"}"""),
        )
        server.enqueue(
            jsonResponse("""{"url":{"zh":"$host/app/dict_zh.json"}}"""),
        )
        server.enqueue(jsonResponse(APPEARANCE))
        server.enqueue(jsonResponse(DICTIONARY))
        server.enqueue(
            jsonResponse(
                """{"code":0,"message":"Success","data":[{"asset_id":1267,"asset_name":"role_1407_1004.png","asset_code":"1004","asset_type":"character_skin_atlas","rarity":"common"}]}""",
            ),
        )

        val client = OkHttpClient.Builder()
            .addInterceptor(
                HeaderInterceptor(
                    options = ClientHeaderOptions(apiOrigin = server.url("/")),
                    tokenProvider = TokenProvider { "must-not-be-sent" },
                ),
            )
            .build()
        val transport = OkHttpTransport(client)
        val apiClient = ApiClient(
            baseUrl = server.url("/").toString(),
            transport = transport,
            json = json,
            retryPolicy = RetryPolicy(maxAttempts = 1),
            sleeper = Sleeper { },
        )
        val publicJsonClient = PublicJsonClient(
            transport = transport,
            json = json,
            retryPolicy = RetryPolicy(maxAttempts = 1),
            sleeper = Sleeper { },
        )
        val source = KuroCatalogRemoteSource(
            apiClient = apiClient,
            publicJsonClient = publicJsonClient,
            clock = { 123L },
        )

        val result = source.fetch()

        val catalog = (result as ApiResult.Success).value
        assertEquals(123L, catalog.fetchedAtEpochMs)
        assertEquals(host, catalog.assetsHost)
        assertEquals(1, catalog.characters.size)
        val character = catalog.characters.single()
        assertEquals("角色甲 · 系列一", character.displayName)
        assertEquals(1407, character.roleId)
        assertEquals("$host/character/c.png", character.image?.url)

        val expectedPaths = listOf(
            "/api/common/activity-config",
            "/app/json-host/appearance_asset_host.json",
            "/app/json-host/dict_host.json",
            "/app/asset.json",
            "/app/dict_zh.json",
            "/api/common/atlas",
        )
        for (path in expectedPaths) {
            val request = server.takeRequest()
            assertEquals(path, request.path)
            assertNull(request.getHeader("Authorization"))
        }
        assertEquals(6, server.requestCount)
    }

    @Test
    fun missingActivityConfigDataIsParseFailure() = runTest {
        server.enqueue(jsonResponse("""{"code":0,"message":"Success","data":null}"""))
        val source = source(maxAttempts = 1)

        val result = source.fetch()

        assertTrue(result is ApiResult.Failure)
        assertEquals(ApiErrorKind.PARSE, (result as ApiResult.Failure).error.kind)
    }

    private fun source(maxAttempts: Int): KuroCatalogRemoteSource {
        val client = OkHttpClient()
        val transport = OkHttpTransport(client)
        val apiClient = ApiClient(
            baseUrl = server.url("/").toString(),
            transport = transport,
            json = json,
            retryPolicy = RetryPolicy(maxAttempts = maxAttempts),
            sleeper = Sleeper { },
        )
        return KuroCatalogRemoteSource(
            apiClient = apiClient,
            publicJsonClient = PublicJsonClient(
                transport = transport,
                json = json,
                retryPolicy = RetryPolicy(maxAttempts = maxAttempts),
                sleeper = Sleeper { },
            ),
        )
    }

    private fun jsonResponse(body: String): MockResponse =
        MockResponse()
            .setResponseCode(200)
            .setHeader("Content-Type", "application/json")
            .setBody(body)

    private companion object {
        const val APPEARANCE = """
            {
              "character_skin": {
                "2": {"game_role_id": 1407, "url": "character/c.png"}
              },
              "character_skin_atlas": {
                "1267": {"height_light_id": 2, "game_role_id": 0, "url": "character_atlas/c.png"}
              },
              "accessory": {},
              "accessory_atlas": {},
              "emote": {},
              "emote_atlas": {}
            }
        """

        const val DICTIONARY = """
            {
              "character": {"1407": "角色甲"},
              "series": {"1004": "系列一"},
              "accessory": {},
              "emote": {}
            }
        """
    }
}
