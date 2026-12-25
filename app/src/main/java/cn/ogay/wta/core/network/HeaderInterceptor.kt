package cn.ogay.wta.core.network

import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.Response
import java.security.SecureRandom

data class BrowserHeaderOptions(
    val userAgent: String = ApiConfig.BROWSER_USER_AGENT,
    val origin: String = ApiConfig.BROWSER_ORIGIN,
    val referer: String = ApiConfig.BROWSER_REFERER,
    val acceptLanguage: String = ApiConfig.BROWSER_ACCEPT_LANGUAGE,
    val useBlmHeaders: Boolean = true,
)

data class ClientHeaderOptions(
    val apiOrigin: HttpUrl,
    val appUserAgent: String = ApiConfig.APP_USER_AGENT,
    val browser: BrowserHeaderOptions? = null,
)

interface BlmIdentityStore {
    fun cid(): String?

    fun storeCid(cid: String)
}

/**
 * Adds the app's default headers and resolves auth requirements from the
 * request tag. The session bearer token is sent only to the configured API
 * origin, never to CDN hosts. The PC browser / X-BLM header profile is opt-in
 * and off by default (see [ApiConfig.BROWSER_HEADERS_ENABLED]).
 */
class HeaderInterceptor(
    private val options: ClientHeaderOptions,
    private val tokenProvider: TokenProvider,
    private val blmIdentityStore: BlmIdentityStore? = null,
    private val fridGenerator: () -> String = ::newFrid,
) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val isApiRequest = request.url.host.equals(options.apiOrigin.host, ignoreCase = true) &&
            request.url.port == options.apiOrigin.port
        val browser = options.browser
        val browserActive = isApiRequest && browser != null

        val builder = request.newBuilder()
        if (browserActive) {
            builder
                .header("User-Agent", browser.userAgent)
                .header("Accept", "application/json, text/plain, */*")
                .header("Origin", browser.origin)
                .header("Referer", browser.referer)
            if (browser.acceptLanguage.isNotBlank()) {
                builder.header("Accept-Language", browser.acceptLanguage)
            }
            if (browser.useBlmHeaders) {
                builder.header("X-BLM-FRID", fridGenerator())
                blmIdentityStore?.cid()
                    ?.takeIf { it.isNotBlank() }
                    ?.let { builder.header("X-BLM-CID", it) }
            }
        } else {
            builder
                .header("User-Agent", options.appUserAgent)
                .header("Accept", "application/json")
        }

        if (isApiRequest) {
            val token = when (val auth = request.authRequirement()) {
                RequestAuth.None -> null
                RequestAuth.Session -> tokenProvider.token()
                is RequestAuth.Token -> auth.value
            }
            if (!token.isNullOrBlank()) {
                builder.header("Authorization", "Bearer $token")
            }
        }

        val response = chain.proceed(builder.build())
        if (browserActive && browser.useBlmHeaders && response.code in 200..299) {
            val cid = blmIdentityStore?.cid()
            if (cid.isNullOrBlank()) {
                response.header("X-Request-ID")
                    ?.takeIf { it.isNotBlank() }
                    ?.let { blmIdentityStore?.storeCid(it) }
            }
        }
        return response
    }
}

private val random = SecureRandom()

private fun newFrid(): String {
    val bytes = ByteArray(16)
    random.nextBytes(bytes)
    return bytes.joinToString(separator = "") { byte ->
        (byte.toInt() and 0xFF).toString(16).padStart(2, '0')
    }
}
