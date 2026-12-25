package cn.ogay.wta.core.network

object ApiConfig {
    const val DEFAULT_API_BASE_URL = "https://api-mc-wuwatappo.kurogames-global.com"
    const val APP_USER_AGENT = "WuwaTappo/1.0.0"

    /**
     * Public and read endpoints work without the PC browser headers. Keep them
     * opt-in so they can be enabled if a future endpoint proves to require them.
     */
    const val BROWSER_HEADERS_ENABLED = false

    const val BROWSER_USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/142.0.0.0 Safari/537.36"
    const val BROWSER_ORIGIN = "https://wuwatappo.kurogames-global.com"
    const val BROWSER_REFERER = "https://wuwatappo.kurogames-global.com/"
    const val BROWSER_ACCEPT_LANGUAGE = "zh-CN,zh;q=0.9,en;q=0.8"
}
