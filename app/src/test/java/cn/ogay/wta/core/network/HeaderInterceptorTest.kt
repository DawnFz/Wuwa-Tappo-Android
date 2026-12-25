package cn.ogay.wta.core.network

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class HeaderInterceptorTest {
    private lateinit var apiServer: MockWebServer
    private lateinit var cdnServer: MockWebServer

    @Before
    fun setUp() {
        apiServer = MockWebServer()
        apiServer.start()
        cdnServer = MockWebServer()
        cdnServer.start()
    }

    @After
    fun tearDown() {
        apiServer.shutdown()
        cdnServer.shutdown()
    }

    @Test
    fun defaultHeadersAndSessionAuthorizationApplyOnlyToApiOrigin() {
        apiServer.enqueue(MockResponse().setResponseCode(200).setBody("{}"))
        val client = client(ClientHeaderOptions(apiOrigin = apiServer.url("/")))

        client.newCall(
            Request.Builder()
                .url(apiServer.url("/api/test"))
                .withAuth(RequestAuth.Session)
                .get()
                .build(),
        ).execute().close()

        val apiRequest = apiServer.takeRequest()
        assertEquals("WuwaTappo/1.0.0", apiRequest.getHeader("User-Agent"))
        assertEquals("application/json", apiRequest.getHeader("Accept"))
        assertEquals("Bearer session-token", apiRequest.getHeader("Authorization"))
        assertNull(apiRequest.getHeader("X-BLM-FRID"))
        assertNull(apiRequest.getHeader("Origin"))

        cdnServer.enqueue(MockResponse().setResponseCode(200).setBody("{}"))
        client.newCall(
            Request.Builder()
                .url(cdnServer.url("/character/a.png"))
                .withAuth(RequestAuth.Session)
                .get()
                .build(),
        ).execute().close()

        val cdnRequest = cdnServer.takeRequest()
        assertEquals("WuwaTappo/1.0.0", cdnRequest.getHeader("User-Agent"))
        assertNull(cdnRequest.getHeader("Authorization"))
    }

    @Test
    fun explicitTokenOverridesSessionToken() {
        apiServer.enqueue(MockResponse().setResponseCode(200).setBody("{}"))
        val client = client(ClientHeaderOptions(apiOrigin = apiServer.url("/")))

        client.newCall(
            Request.Builder()
                .url(apiServer.url("/api/test"))
                .withAuth(RequestAuth.Token("explicit-token"))
                .get()
                .build(),
        ).execute().close()

        val request = apiServer.takeRequest()
        assertEquals("Bearer explicit-token", request.getHeader("Authorization"))
    }

    @Test
    fun browserHeadersAreOptInAndCaptureFirstRequestIdAsCid() {
        val store = FakeBlmStore()
        val options = ClientHeaderOptions(
            apiOrigin = apiServer.url("/"),
            browser = BrowserHeaderOptions(useBlmHeaders = true),
        )
        val client = client(options, store, fridGenerator = { "0123456789abcdef0123456789abcdef" })
        apiServer.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("X-Request-ID", "cid-first")
                .setBody("{}"),
        )

        client.newCall(
            Request.Builder()
                .url(apiServer.url("/api/common/activity-config"))
                .withAuth(RequestAuth.None)
                .get()
                .build(),
        ).execute().close()

        val first = apiServer.takeRequest()
        assertTrue(first.getHeader("User-Agent")!!.contains("Mozilla/5.0"))
        assertEquals("https://wuwatappo.kurogames-global.com", first.getHeader("Origin"))
        assertEquals("https://wuwatappo.kurogames-global.com/", first.getHeader("Referer"))
        assertEquals("zh-CN,zh;q=0.9,en;q=0.8", first.getHeader("Accept-Language"))
        assertEquals("0123456789abcdef0123456789abcdef", first.getHeader("X-BLM-FRID"))
        assertNull(first.getHeader("X-BLM-CID"))
        assertNull(first.getHeader("Authorization"))
        assertEquals("cid-first", store.cid)

        apiServer.enqueue(MockResponse().setResponseCode(200).setBody("{}"))
        client.newCall(
            Request.Builder()
                .url(apiServer.url("/api/common/activity-config"))
                .withAuth(RequestAuth.None)
                .get()
                .build(),
        ).execute().close()

        val second = apiServer.takeRequest()
        assertEquals("cid-first", second.getHeader("X-BLM-CID"))
    }

    @Test
    fun browserHeadersDoNotLeakToCdnRequests() {
        val options = ClientHeaderOptions(
            apiOrigin = apiServer.url("/"),
            browser = BrowserHeaderOptions(useBlmHeaders = true),
        )
        val client = client(options, FakeBlmStore())
        cdnServer.enqueue(MockResponse().setResponseCode(200).setBody("{}"))

        client.newCall(
            Request.Builder()
                .url(cdnServer.url("/character/a.png"))
                .withAuth(RequestAuth.Session)
                .get()
                .build(),
        ).execute().close()

        val request = cdnServer.takeRequest()
        assertEquals("WuwaTappo/1.0.0", request.getHeader("User-Agent"))
        assertNull(request.getHeader("Authorization"))
        assertNull(request.getHeader("Origin"))
        assertNull(request.getHeader("Referer"))
        assertNull(request.getHeader("X-BLM-FRID"))
    }

    private fun client(
        options: ClientHeaderOptions,
        store: BlmIdentityStore? = null,
        fridGenerator: () -> String = { "0".repeat(32) },
    ): OkHttpClient = OkHttpClient.Builder()
        .addInterceptor(
            HeaderInterceptor(
                options = options,
                tokenProvider = TokenProvider { "session-token" },
                blmIdentityStore = store,
                fridGenerator = fridGenerator,
            ),
        )
        .build()

    private class FakeBlmStore : BlmIdentityStore {
        var cid: String? = null

        override fun cid(): String? = cid

        override fun storeCid(cid: String) {
            this.cid = cid
        }
    }
}
