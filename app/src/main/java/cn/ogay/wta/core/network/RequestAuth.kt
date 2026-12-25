package cn.ogay.wta.core.network

import okhttp3.Request

sealed interface RequestAuth {
    data object None : RequestAuth
    data object Session : RequestAuth
    data class Token(val value: String) : RequestAuth
}

fun interface TokenProvider {
    fun token(): String?
}

internal data class AuthTag(val auth: RequestAuth)

internal fun Request.Builder.withAuth(auth: RequestAuth): Request.Builder =
    tag(AuthTag::class.java, AuthTag(auth))

internal fun Request.authRequirement(): RequestAuth =
    tag(AuthTag::class.java)?.auth ?: RequestAuth.None
