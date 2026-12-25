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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class KuroRoomApiTest {
    private lateinit var server: MockWebServer
    private lateinit var api: KuroRoomApi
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
        api = KuroRoomApi(apiClient)
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun roomWritesUseExpectedRoutesBodiesAndParseRoomNumbers() = runTest {
        server.enqueue(response("""{"code":0,"message":"Success","data":{"room_no":"12345"}}"""))
        server.enqueue(response("""{"code":0,"message":"Success","data":{"room_no":67890}}"""))
        server.enqueue(response("""{"code":0,"message":"Success","data":null}"""))
        server.enqueue(response("""{"code":0,"message":"Success","data":null}"""))

        val created = api.createRoom()
        val random = api.randomJoin()
        val joined = api.joinRoom("12345")
        val published = api.setPublic("12345", true)

        assertEquals("12345", (created as ApiResult.Success).value)
        assertEquals("67890", (random as ApiResult.Success).value)
        assertTrue(joined is ApiResult.Success)
        assertTrue(published is ApiResult.Success)

        val createRequest = server.takeRequest()
        assertEquals("POST", createRequest.method)
        assertEquals("/api/frontend/rooms", createRequest.path)
        assertEquals("Bearer session-token", createRequest.getHeader("Authorization"))
        assertEquals("{}", createRequest.body.readUtf8())

        val randomRequest = server.takeRequest()
        assertEquals("POST", randomRequest.method)
        assertEquals("/api/frontend/rooms/random-join", randomRequest.path)

        val joinRequest = server.takeRequest()
        assertEquals("POST", joinRequest.method)
        assertEquals("/api/frontend/rooms/join", joinRequest.path)
        val joinBody = json.parseToJsonElement(joinRequest.body.readUtf8()).jsonObject
        assertEquals("12345", joinBody["room_no"]?.jsonPrimitive?.content)

        val publicRequest = server.takeRequest()
        assertEquals("POST", publicRequest.method)
        assertEquals("/api/frontend/rooms/public", publicRequest.path)
        val publicBody = json.parseToJsonElement(publicRequest.body.readUtf8()).jsonObject
        assertEquals("12345", publicBody["room_no"]?.jsonPrimitive?.content)
        assertEquals(true, publicBody["is_public"]?.jsonPrimitive?.content?.toBoolean())
    }

    @Test
    fun businessFailurePreservesCodeMessageAndRequestId() = runTest {
        server.enqueue(
            response(
                """{"code":80003,"message":"Already in a room","request_id":"rid-3"}""",
            ),
        )

        val result = api.joinRoom("12345")

        val error = (result as ApiResult.Failure).error
        assertEquals(ApiErrorKind.BUSINESS, error.kind)
        assertEquals(80003, error.code)
        assertEquals("Already in a room", error.serverMessage)
        assertEquals("rid-3", error.requestId)
    }

    @Test
    fun missingRoomNumberIsAParseFailureWithoutRetry() = runTest {
        server.enqueue(response("""{"code":0,"message":"Success","data":{}}"""))

        val result = api.createRoom()

        assertEquals(ApiErrorKind.PARSE, (result as ApiResult.Failure).error.kind)
        assertEquals(1, server.requestCount)
    }

    private fun response(body: String): MockResponse = MockResponse()
        .setResponseCode(200)
        .setHeader("Content-Type", "application/json")
        .setBody(body)
}
