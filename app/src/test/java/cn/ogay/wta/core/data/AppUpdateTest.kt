package cn.ogay.wta.core.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import cn.ogay.wta.core.network.ClientHeaderOptions
import cn.ogay.wta.core.network.HeaderInterceptor
import cn.ogay.wta.core.network.OkHttpTransport
import cn.ogay.wta.core.network.PublicJsonClient
import cn.ogay.wta.core.network.RetryPolicy
import cn.ogay.wta.core.network.Sleeper
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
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

@OptIn(ExperimentalCoroutinesApi::class)
class AppUpdateTest {
    private lateinit var server: MockWebServer
    private lateinit var json: Json
    private lateinit var publicJsonClient: PublicJsonClient

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        json = Json { isLenient = true; ignoreUnknownKeys = true }
        val tokenHolder = SessionTokenHolder().apply { set("secret-session-token") }
        val client = OkHttpClient.Builder()
            .addInterceptor(
                HeaderInterceptor(
                    options = ClientHeaderOptions(apiOrigin = "https://api-mc-wuwatappo.kurogames-global.com".let { okhttp3.HttpUrl.Builder().scheme("https").host("api-mc-wuwatappo.kurogames-global.com").build() }),
                    tokenProvider = tokenHolder,
                ),
            )
            .build()
        publicJsonClient = PublicJsonClient(
            transport = OkHttpTransport(client),
            json = json,
            retryPolicy = RetryPolicy(maxAttempts = 1),
            sleeper = Sleeper { },
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun isNewerComparesSemVerAndPrereleaseCorrectly() {
        assertTrue(AppUpdateRules.isNewer("0.2.4", "0.2.3"))
        assertTrue(AppUpdateRules.isNewer("v1.0.0", "0.9.9"))
        assertTrue(AppUpdateRules.isNewer("0.2.4", "0.2.4-test.20261226-204837"))
        assertFalse(AppUpdateRules.isNewer("0.2.3", "0.2.4-test.20261226-204837"))
        assertFalse(AppUpdateRules.isNewer("0.2.3", "0.2.3"))
        assertFalse(AppUpdateRules.isNewer("0.2.2", "0.2.3"))
        assertFalse(AppUpdateRules.isNewer("invalid", "0.2.3"))
    }

    @Test
    fun sanitizeReleaseUrlAllowsOnlyApprovedHttpsOrigins() {
        assertEquals(
            "https://github.com/DawnFz/Wuwa-Tappo-Android/releases/tag/v0.2.4",
            AppUpdateRules.sanitizeReleaseUrl("https://github.com/DawnFz/Wuwa-Tappo-Android/releases/tag/v0.2.4"),
        )
        assertEquals(
            "https://wta.ogay.cn/download",
            AppUpdateRules.sanitizeReleaseUrl("https://wta.ogay.cn/download"),
        )
        assertEquals(
            AppUpdateRules.DEFAULT_RELEASE_PAGE,
            AppUpdateRules.sanitizeReleaseUrl("https://evil.example/fake.apk"),
        )
        assertEquals(
            AppUpdateRules.DEFAULT_RELEASE_PAGE,
            AppUpdateRules.sanitizeReleaseUrl("http://wta.ogay.cn/download"),
        )
        assertEquals(
            AppUpdateRules.DEFAULT_RELEASE_PAGE,
            AppUpdateRules.sanitizeReleaseUrl("https://github.com/other/repo/releases"),
        )
    }

    @Test
    fun parseResponseAndNotesHandleWorkerAndGitHubFormats() {
        val worker = AppUpdateRules.parseResponse(
            json.parseToJsonElement(
                """{"version":"0.2.4","tag":"v0.2.4","publishedAt":"2026-12-26T12:00:00Z","url":"https://github.com/DawnFz/Wuwa-Tappo-Android/releases/tag/v0.2.4","notes":"### Added\n- **宝箱**：支持 `auto` 模式（[PR #1](https://github.com/DawnFz/Wuwa-Tappo-Android/pull/1)）\n### Fixed\n- 修复显示"}""",
            ),
        )!!
        assertEquals("0.2.4", worker.version)
        assertEquals("2026-12-26", AppUpdateRules.formatDateLabel(worker.publishedAt))
        val lines = AppUpdateRules.parseNotes(worker.notes)
        assertEquals(
            listOf(
                AppUpdateRules.NoteLine(AppUpdateRules.NoteLineKind.HEADING, "新增"),
                AppUpdateRules.NoteLine(AppUpdateRules.NoteLineKind.BULLET, "**宝箱**：支持 auto 模式（PR #1）"),
                AppUpdateRules.NoteLine(AppUpdateRules.NoteLineKind.HEADING, "修复"),
                AppUpdateRules.NoteLine(AppUpdateRules.NoteLineKind.BULLET, "修复显示"),
            ),
            lines,
        )

        val gh = AppUpdateRules.parseResponse(
            json.parseToJsonElement(
                """{"tag_name":"v0.2.5","published_at":"2026-12-27T01:00:00Z","html_url":"https://github.com/DawnFz/Wuwa-Tappo-Android/releases/tag/v0.2.5","body":"### Changed\n- 调整文案"}""",
            ),
        )!!
        assertEquals("0.2.5", gh.version)
        assertEquals("v0.2.5", gh.tag)
        assertEquals("变更", AppUpdateRules.parseNotes(gh.notes).first().text)
    }

    @Test
    fun checkerSendsNoAuthFallsBackThrottlesAndRespectsIgnoredVersion() = runTest {
        var now = 1_000_000L
        val store = AppSettingsStore(memoryPrefs())
        val primary = server.url("/primary").toString()
        val fallback = server.url("/fallback").toString()
        val checker = AppUpdateChecker(
            publicJsonClient = publicJsonClient,
            appSettingsStore = store,
            endpoints = listOf(primary, fallback),
            ioDispatcher = UnconfinedTestDispatcher(testScheduler),
            clock = { now },
        )

        // Primary 502 -> falls back to GitHub-style payload without any Authorization header.
        server.enqueue(MockResponse().setResponseCode(502).setBody("""{"error":"upstream"}"""))
        server.enqueue(
            MockResponse().setResponseCode(200).setHeader("Content-Type", "application/json")
                .setBody("""{"tag_name":"v0.2.4","published_at":"2026-12-26T00:00:00Z","html_url":"https://github.com/DawnFz/Wuwa-Tappo-Android/releases/tag/v0.2.4","body":"### Added\n- 宝箱"}"""),
        )
        val first = checker.checkAuto("0.2.3")
        assertEquals("0.2.4", first?.version)
        val req1 = server.takeRequest()
        val req2 = server.takeRequest()
        assertEquals("/primary", req1.path)
        assertEquals("/fallback", req2.path)
        assertNull(req1.getHeader("Authorization"))
        assertNull(req2.getHeader("Authorization"))

        // Auto check throttled inside 12h window
        now += 60_000L
        assertNull(checker.checkAuto("0.2.3"))
        assertEquals(2, server.requestCount)

        // Manual check bypasses 12h throttle (advance past 1m in-memory cache so HTTP runs)
        now += AppUpdateChecker.MANUAL_CACHE_INTERVAL_MS + 1L
        server.enqueue(
            MockResponse().setResponseCode(200).setHeader("Content-Type", "application/json")
                .setBody("""{"version":"0.2.4","tag":"v0.2.4","publishedAt":"2026-12-26T00:00:00Z","url":"https://wta.ogay.cn","notes":""}"""),
        )
        val manual = checker.checkManual("0.2.4")
        assertEquals(UpdateCheckResult.UpToDate("0.2.4"), manual)
        assertEquals(3, server.requestCount)

        // Ignore version suppresses future auto prompts for that exact version after interval expires.
        checker.ignoreVersion("0.2.4")
        now += AppUpdateChecker.AUTO_CHECK_INTERVAL_MS + 1L
        server.enqueue(
            MockResponse().setResponseCode(200).setHeader("Content-Type", "application/json")
                .setBody("""{"version":"0.2.4","tag":"v0.2.4","publishedAt":"","url":"https://wta.ogay.cn","notes":""}"""),
        )
        assertNull(checker.checkAuto("0.2.3"))
    }

    @Test
    fun manualCheckSilentlyReusesSuccessWithinOneMinuteAndAllowsImmediateRetryAfterFailure() = runTest {
        var now = 2_000_000L
        val checker = AppUpdateChecker(
            publicJsonClient = publicJsonClient,
            appSettingsStore = AppSettingsStore(memoryPrefs()),
            endpoints = listOf(server.url("/update").toString()),
            ioDispatcher = UnconfinedTestDispatcher(testScheduler),
            clock = { now },
        )

        server.enqueue(
            MockResponse().setResponseCode(200).setHeader("Content-Type", "application/json")
                .setBody("""{"version":"0.2.4","tag":"v0.2.4","publishedAt":"2026-12-26T00:00:00Z","url":"https://wta.ogay.cn/download","notes":""}"""),
        )
        val first = checker.checkManual("0.2.3")
        assertTrue(first is UpdateCheckResult.Available && first.info.version == "0.2.4")
        assertEquals(1, server.requestCount)

        // Within 1 minute: silent cache hit, zero network request
        now += 30_000L
        val second = checker.checkManual("0.2.3")
        assertTrue(second is UpdateCheckResult.Available && second.info.version == "0.2.4")
        assertEquals(1, server.requestCount)

        now += 29_000L
        val third = checker.checkManual("0.2.4")
        assertEquals(UpdateCheckResult.UpToDate("0.2.4"), third)
        assertEquals(1, server.requestCount)

        // Past 1 minute: hits network again; failure is not cached so immediate retry succeeds
        now += 1_001L
        server.enqueue(MockResponse().setResponseCode(502).setBody("""{"error":"down"}"""))
        val failed = checker.checkManual("0.2.3")
        assertTrue(failed is UpdateCheckResult.Failed)
        assertEquals(2, server.requestCount)

        now += 1L
        server.enqueue(
            MockResponse().setResponseCode(200).setHeader("Content-Type", "application/json")
                .setBody("""{"version":"0.2.4","tag":"v0.2.4","publishedAt":"2026-12-26T00:00:00Z","url":"https://wta.ogay.cn/download","notes":""}"""),
        )
        val retried = checker.checkManual("0.2.3")
        assertTrue(retried is UpdateCheckResult.Available && retried.info.version == "0.2.4")
        assertEquals(3, server.requestCount)
    }

    private fun memoryPrefs(): DataStore<Preferences> = object : DataStore<Preferences> {
        override val data = MutableStateFlow(emptyPreferences())
        override suspend fun updateData(transform: suspend (Preferences) -> Preferences) =
            transform(data.value).also { data.value = it }
    }
}
