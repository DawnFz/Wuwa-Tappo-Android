package cn.ogay.wta.core.data

import cn.ogay.wta.core.network.ApiClient
import cn.ogay.wta.core.network.ApiResult
import cn.ogay.wta.core.network.OkHttpTransport
import cn.ogay.wta.core.network.RetryPolicy
import cn.ogay.wta.core.network.Sleeper
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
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

class ServerClockTest {
    private lateinit var server: MockWebServer
    private lateinit var apiClient: ApiClient

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        apiClient = ApiClient(
            baseUrl = server.url("/").toString(),
            transport = OkHttpTransport(OkHttpClient()),
            json = Json { isLenient = true; ignoreUnknownKeys = true },
            retryPolicy = RetryPolicy(),
            sleeper = Sleeper { },
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun monotonicAnchorAdvancesWithoutWallClockDependence() {
        var elapsed = 10_000L
        val clock = ServerClock(apiClient, monotonicClock = { elapsed })
        assertFalse(clock.synced.value)
        assertNull(clock.nowMs())

        clock.record(1_700_000_000_000L)
        assertTrue(clock.synced.value)
        assertEquals(1_700_000_000_000L, clock.nowMs())

        elapsed += 45_000L
        assertEquals(1_700_000_045_000L, clock.nowMs())
    }

    @Test
    fun syncReadsActivityConfigOnceUnlessForced() = runTest {
        var elapsed = 1_000L
        val clock = ServerClock(apiClient, monotonicClock = { elapsed })
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody("""{"code":0,"data":{"assets_host":"https://cdn.example","server_time":"1700000100000"}}"""),
        )

        val first = clock.sync() as ApiResult.Success
        assertEquals(1_700_000_100_000L, first.value)
        assertEquals(1, server.requestCount)
        assertEquals("/api/common/activity-config", server.takeRequest().path)

        elapsed += 5_000L
        val cached = clock.sync(force = false) as ApiResult.Success
        assertEquals(1_700_000_105_000L, cached.value)
        assertEquals(1, server.requestCount)

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody("""{"code":0,"data":{"server_time":1700000200000}}"""),
        )
        val forced = clock.sync(force = true) as ApiResult.Success
        assertEquals(1_700_000_200_000L, forced.value)
        assertEquals(2, server.requestCount)
    }
}
