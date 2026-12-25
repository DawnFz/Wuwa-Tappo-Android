package cn.ogay.wta.core.network

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.ConnectException

class ApiClientTest {
    private lateinit var server: MockWebServer
    private lateinit var sleeper: RecordingSleeper

    private val json = Json { isLenient = true }

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        sleeper = RecordingSleeper()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun successEnvelopeReturnsData() = runTest {
        server.enqueue(jsonResponse("""{"code":0,"message":"Success","request_id":"rid","data":{"value":7}}"""))
        val client = client()

        val result = client.get("/api/test", RequestAuth.None)

        val data = (result as ApiResult.Success).value
        assertEquals(7, data?.jsonObject?.get("value")?.jsonPrimitive?.int)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun businessErrorKeepsServerFieldsWithoutRetrying() = runTest {
        server.enqueue(
            jsonResponse(
                """{"code":30002,"message":"Preset does not exist","request_id":"rid"}""",
            ),
        )
        val client = client()

        val result = client.get("/api/frontend/presets", RequestAuth.None)

        val error = (result as ApiResult.Failure).error
        assertEquals(ApiErrorKind.BUSINESS, error.kind)
        assertEquals(30002, error.code)
        assertEquals("Preset does not exist", error.serverMessage)
        assertEquals("rid", error.requestId)
        assertEquals(200, error.httpStatus)
        assertEquals(1, server.requestCount)
        assertTrue(sleeper.delays.isEmpty())
    }

    @Test
    fun authFailureIsNotRetried() = runTest {
        server.enqueue(
            jsonResponse(
                """{"code":10003,"message":"Invalid token","request_id":"rid"}""",
                responseCode = 401,
            ),
        )
        val client = client(RetryPolicy(maxAttempts = 3))

        val result = client.get("/api/frontend/user/me")

        val error = (result as ApiResult.Failure).error
        assertEquals(ApiErrorKind.AUTH, error.kind)
        assertEquals("Invalid token", error.serverMessage)
        assertEquals(1, server.requestCount)
        assertTrue(sleeper.delays.isEmpty())
    }

    @Test
    fun rateLimitRetriesWithRateLimitBackoffThenSucceeds() = runTest {
        server.enqueue(
            jsonResponse(
                """{"code":10007,"message":"Access forbidden","request_id":"rid-1"}""",
                responseCode = 403,
            ),
        )
        server.enqueue(jsonResponse("""{"code":0,"message":"Success","data":true}"""))
        val client = client(
            RetryPolicy(
                maxAttempts = 2,
                networkBaseDelayMs = 10,
                rateLimitBaseDelayMs = 5_000,
                maxDelayMs = 10_000,
            ),
        )

        val result = client.get("/api/frontend/user/me")

        assertTrue(result is ApiResult.Success)
        assertEquals(2, server.requestCount)
        assertEquals(listOf(5_000L), sleeper.delays)
    }

    @Test
    fun nonRetryablePostDoesNotRetryOnRateLimit() = runTest {
        server.enqueue(
            jsonResponse(
                """{"code":10007,"message":"Access forbidden","request_id":"rid"}""",
                responseCode = 403,
            ),
        )
        val client = client(RetryPolicy(maxAttempts = 3, rateLimitBaseDelayMs = 5_000))

        val result = client.post(
            path = "/api/frontend/user/me/appearance",
            body = buildJsonObject { put("character_asset_id", 1) },
            auth = RequestAuth.None,
            retryable = false,
        )

        val error = (result as ApiResult.Failure).error
        assertEquals(ApiErrorKind.RATE_LIMITED, error.kind)
        assertEquals(1, server.requestCount)
        assertTrue(sleeper.delays.isEmpty())
    }

    @Test
    fun plainHttpErrorUsesBodyAsServerMessage() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(404)
                .setBody("Cannot GET /api/frontend/does-not-exist"),
        )
        val client = client()

        val result = client.get("/api/frontend/does-not-exist", RequestAuth.None)

        val error = (result as ApiResult.Failure).error
        assertEquals(ApiErrorKind.HTTP, error.kind)
        assertEquals(404, error.httpStatus)
        assertEquals("Cannot GET /api/frontend/does-not-exist", error.serverMessage)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun malformedSuccessBodyIsParseFailure() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody("not json"))
        val client = client()

        val result = client.get("/api/common/atlas", RequestAuth.None)

        val error = (result as ApiResult.Failure).error
        assertEquals(ApiErrorKind.PARSE, error.kind)
        assertEquals(200, error.httpStatus)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun emptySuccessBodyReturnsNullData() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody(""))
        val client = client()

        val result = client.get("/api/auth/uid-send-code", RequestAuth.None)

        assertTrue(result is ApiResult.Success)
        assertNull((result as ApiResult.Success).value)
    }

    @Test
    fun putAndDeleteSendJsonBodiesToTheirRoutes() = runTest {
        server.enqueue(jsonResponse("""{"code":0,"message":"Success","data":true}"""))
        server.enqueue(jsonResponse("""{"code":0,"message":"Success","data":true}"""))
        val client = client()
        val body = buildJsonObject { put("preset_id", 7) }

        assertTrue(client.put("/api/frontend/presets", body, RequestAuth.None) is ApiResult.Success)
        assertTrue(client.delete("/api/frontend/presets", body, RequestAuth.None) is ApiResult.Success)

        val put = server.takeRequest()
        assertEquals("PUT", put.method)
        assertEquals("/api/frontend/presets", put.path)
        assertEquals(7, json.parseToJsonElement(put.body.readUtf8()).jsonObject["preset_id"]?.jsonPrimitive?.int)
        val delete = server.takeRequest()
        assertEquals("DELETE", delete.method)
        assertEquals("/api/frontend/presets", delete.path)
        assertEquals(7, json.parseToJsonElement(delete.body.readUtf8()).jsonObject["preset_id"]?.jsonPrimitive?.int)
    }

    @Test
    fun networkFailureIsRetriedWithNetworkBackoff() = runTest {
        var attempts = 0
        val transport = HttpTransport {
            attempts++
            if (attempts == 1) {
                throw ConnectException("refused")
            }
            HttpResponseData(
                statusCode = 200,
                headers = Headers.headersOf("Content-Type", "application/json"),
                body = """{"code":0,"message":"Success","data":true}""".toByteArray(),
            )
        }
        val client = ApiClient(
            baseUrl = "https://api.example.test",
            transport = transport,
            json = json,
            retryPolicy = RetryPolicy(maxAttempts = 2, networkBaseDelayMs = 750),
            sleeper = sleeper,
        )

        val result = client.get("/api/test", RequestAuth.None)

        assertTrue(result is ApiResult.Success)
        assertEquals(2, attempts)
        assertEquals(listOf(750L), sleeper.delays)
    }

    private fun client(policy: RetryPolicy = RetryPolicy()): ApiClient = ApiClient(
        baseUrl = server.url("/").toString(),
        transport = OkHttpTransport(OkHttpClient()),
        json = json,
        retryPolicy = policy,
        sleeper = sleeper,
    )

    private fun jsonResponse(body: String, responseCode: Int = 200): MockResponse =
        MockResponse()
            .setResponseCode(responseCode)
            .setHeader("Content-Type", "application/json")
            .setBody(body)

    private class RecordingSleeper : Sleeper {
        val delays = mutableListOf<Long>()

        override suspend fun sleep(millis: Long) {
            delays += millis
        }
    }
}
