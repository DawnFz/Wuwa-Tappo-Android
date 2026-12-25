package cn.ogay.wta.core.data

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
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class KuroAuthApiTest {
    private lateinit var server: MockWebServer
    private lateinit var authApi: KuroAuthApi

    private val json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
        isLenient = true
    }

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
        authApi = KuroAuthApi(apiClient, json)
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun uidSendCodeUsesExpectedRouteBodyAndNoAuthorization() = runTest {
        server.enqueue(jsonResponse("""{"code":0,"message":"Success","data":null}"""))

        val result = authApi.requestUidCode(123456789L)

        assertTrue(result is ApiResult.Success)
        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/api/auth/uid-send-code", request.path)
        assertNull(request.getHeader("Authorization"))
        assertTrue(request.getHeader("Content-Type")!!.startsWith("application/json"))
        val body = json.parseToJsonElement(request.body.readUtf8()).jsonObject
        assertEquals(123456789, body["playerId"]?.jsonPrimitive?.int)
    }

    @Test
    fun uidLoginParsesTokenAndExpiry() = runTest {
        server.enqueue(
            jsonResponse(
                """{"code":0,"message":"Success","data":{"token":"issued-token","expire_time":1700000000}}""",
            ),
        )

        val result = authApi.loginWithUid(123456789L, 654321)

        val issued = (result as ApiResult.Success).value
        assertEquals("issued-token", issued.token)
        assertEquals(1_700_000_000_000L, issued.expireAtMs)
        val request = server.takeRequest()
        assertEquals("/api/auth/uid-login", request.path)
        assertNull(request.getHeader("Authorization"))
        val body = json.parseToJsonElement(request.body.readUtf8()).jsonObject
        assertEquals(123456789, body["playerId"]?.jsonPrimitive?.int)
        assertEquals(654321, body["code"]?.jsonPrimitive?.int)
    }

    @Test
    fun loginBusinessFailureKeepsServerMessage() = runTest {
        server.enqueue(
            jsonResponse(
                """{"code":10035,"message":"验证码错误","request_id":"rid"}""",
            ),
        )

        val result = authApi.loginWithUid(123456789L, 654321)

        val error = (result as ApiResult.Failure).error
        assertEquals(ApiErrorKind.BUSINESS, error.kind)
        assertEquals(10035, error.code)
        assertEquals("验证码错误", error.serverMessage)
    }

    @Test
    fun fetchProfileUsesExplicitTokenAndDecodesModel() = runTest {
        server.enqueue(jsonResponse(PROFILE_ENVELOPE))

        val result = authApi.fetchProfile("profile-token")

        val profile = (result as ApiResult.Success).value
        assertEquals("tester", profile.nickname)
        assertEquals("123456789", profile.playerId)
        assertEquals("1407", profile.roleId)
        assertEquals(2, profile.character?.id)
        assertEquals(3, profile.character?.myX)
        assertEquals(1, profile.emote.size)
        assertEquals(1615, profile.emote.first().id)
        val request = server.takeRequest()
        assertEquals("/api/frontend/user/me", request.path)
        assertEquals("Bearer profile-token", request.getHeader("Authorization"))
    }

    @Test
    fun renewParsesExpireAtMillis() = runTest {
        server.enqueue(
            jsonResponse(
                """{"code":0,"message":"Success","data":{"expire_at_ms":1798690945193}}""",
            ),
        )

        val result = authApi.renewToken("profile-token")

        assertEquals(1798690945193L, (result as ApiResult.Success).value)
        val request = server.takeRequest()
        assertEquals("/api/frontend/user/renew-token", request.path)
        assertEquals("Bearer profile-token", request.getHeader("Authorization"))
    }

    @Test
    fun renewAcceptsBooleanConfirmationWithoutTimestamp() = runTest {
        server.enqueue(jsonResponse("""{"code":0,"message":"Success","data":true}"""))

        val result = authApi.renewToken("profile-token")

        assertTrue(result is ApiResult.Success)
        assertNull((result as ApiResult.Success).value)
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
                "accessory": null,
                "emote": [{"id": 1615, "name": "表情", "x": 0, "y": 0, "my_x": 0, "my_y": 0}],
                "unknown_future_field": true
              }
            }
        """
    }
}
