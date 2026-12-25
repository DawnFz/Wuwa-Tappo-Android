package cn.ogay.wta.core.data

import cn.ogay.wta.core.network.TokenProvider

/**
 * Process-local bridge between SessionManager and the OkHttp header interceptor.
 * Tokens are not logged; only the API-origin interceptor reads this value.
 */
class SessionTokenHolder : TokenProvider {
    @Volatile
    private var token: String? = null

    override fun token(): String? = token

    fun set(token: String?) {
        this.token = token?.takeIf { it.isNotBlank() }
    }
}
