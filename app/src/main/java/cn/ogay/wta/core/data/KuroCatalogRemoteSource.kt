package cn.ogay.wta.core.data

import cn.ogay.wta.core.model.Catalog
import cn.ogay.wta.core.network.ApiClient
import cn.ogay.wta.core.network.ApiError
import cn.ogay.wta.core.network.ApiErrorKind
import cn.ogay.wta.core.network.ApiResult
import cn.ogay.wta.core.network.PublicJsonClient
import cn.ogay.wta.core.network.RequestAuth
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** Source of the public catalog; abstracted so repository tests can use fakes. */
interface CatalogRemoteSource {
    suspend fun fetch(): ApiResult<Catalog>
}

/**
 * Fetches the complete public catalog in order: activity config, asset host
 * documents, appearance dictionary, name dictionary and atlas. Requests are
 * deliberately sequential so the service's short request quota is not exceeded.
 */
class KuroCatalogRemoteSource(
    private val apiClient: ApiClient,
    private val publicJsonClient: PublicJsonClient,
    private val parser: CatalogParser = CatalogParser(),
    private val clock: () -> Long = System::currentTimeMillis,
    private val onServerTime: (Long) -> Unit = {},
) : CatalogRemoteSource {
    override suspend fun fetch(): ApiResult<Catalog> {
        val config = when (val result = apiObject(PATH_CONFIG)) {
            is ApiResult.Failure -> return result
            is ApiResult.Success -> result.value
        }
        ServerClock.parseServerTime(config)?.let(onServerTime)
        val assetsHost = config.stringField("assets_host")
            ?: return ApiResult.Failure(parseFailure("活动配置缺少资源域名"))

        val appearanceHost = when (
            val result = publicObject(join(assetsHost, PATH_APPEARANCE_HOST))
        ) {
            is ApiResult.Failure -> return result
            is ApiResult.Success -> result.value
        }
        val appearanceUrl = appearanceHost.stringField("url")
            ?: return ApiResult.Failure(parseFailure("外观资源地址缺失"))

        val dictHost = when (
            val result = publicObject(join(assetsHost, PATH_DICT_HOST))
        ) {
            is ApiResult.Failure -> return result
            is ApiResult.Success -> result.value
        }
        val dictUrl = preferredDictionaryUrl(dictHost)
            ?: return ApiResult.Failure(parseFailure("名称字典地址缺失"))

        val appearance = when (
            val result = publicObject(join(assetsHost, appearanceUrl))
        ) {
            is ApiResult.Failure -> return result
            is ApiResult.Success -> result.value
        }
        val dictionary = when (
            val result = publicObject(join(assetsHost, dictUrl))
        ) {
            is ApiResult.Failure -> return result
            is ApiResult.Success -> result.value
        }
        val atlas = when (val result = apiArray(PATH_ATLAS)) {
            is ApiResult.Failure -> return result
            is ApiResult.Success -> result.value
        }

        return try {
            ApiResult.Success(
                parser.parse(
                    assetsHost = assetsHost,
                    appearance = appearance,
                    dictionary = dictionary,
                    atlas = atlas,
                    fetchedAtEpochMs = clock(),
                ),
            )
        } catch (error: IllegalArgumentException) {
            ApiResult.Failure(ApiError(ApiErrorKind.PARSE, detail = "目录数据格式无法解析"))
        }
    }

    private suspend fun apiObject(path: String): ApiResult<JsonObject> =
        when (val result = apiClient.get(path, RequestAuth.None, retryable = true)) {
            is ApiResult.Failure -> result
            is ApiResult.Success -> {
                (result.value as? JsonObject)
                    ?.let { ApiResult.Success(it) }
                    ?: ApiResult.Failure(ApiError(ApiErrorKind.PARSE, detail = "接口响应格式无效"))
            }
        }

    private suspend fun apiArray(path: String): ApiResult<JsonArray> =
        when (val result = apiClient.get(path, RequestAuth.None, retryable = true)) {
            is ApiResult.Failure -> result
            is ApiResult.Success -> {
                (result.value as? JsonArray)
                    ?.let { ApiResult.Success(it) }
                    ?: ApiResult.Failure(ApiError(ApiErrorKind.PARSE, detail = "接口响应格式无效"))
            }
        }

    private suspend fun publicObject(url: String): ApiResult<JsonObject> =
        when (val result = publicJsonClient.getJson(url)) {
            is ApiResult.Failure -> result
            is ApiResult.Success -> {
                (result.value as? JsonObject)
                    ?.let { ApiResult.Success(it) }
                    ?: ApiResult.Failure(ApiError(ApiErrorKind.PARSE, detail = "资源响应格式无效"))
            }
        }

    private fun preferredDictionaryUrl(dictHost: JsonObject): String? {
        val urls = dictHost["url"] as? JsonObject ?: return null
        for (language in PREFERRED_LANGUAGES) {
            urls.stringField(language)?.let { return it }
        }
        return urls.values
            .asSequence()
            .mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            .firstOrNull { it.isNotBlank() }
    }

    private fun join(base: String, pathOrUrl: String): String {
        if (pathOrUrl.startsWith("https://") || pathOrUrl.startsWith("http://")) {
            return pathOrUrl
        }
        return base.trimEnd('/') + "/" + pathOrUrl.trimStart('/')
    }

    private fun JsonObject.stringField(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

    private fun parseFailure(message: String): ApiError =
        ApiError(kind = ApiErrorKind.PARSE, detail = message)

    private companion object {
        const val PATH_CONFIG = "/api/common/activity-config"
        const val PATH_ATLAS = "/api/common/atlas"
        const val PATH_APPEARANCE_HOST = "/app/json-host/appearance_asset_host.json"
        const val PATH_DICT_HOST = "/app/json-host/dict_host.json"
        val PREFERRED_LANGUAGES = listOf("zh", "en")
    }
}
