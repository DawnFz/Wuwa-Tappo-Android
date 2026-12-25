package cn.ogay.wta.core.network

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

data class ApiEnvelope(
    val code: Int,
    val message: String?,
    val requestId: String?,
    val data: JsonElement?,
)

/**
 * Parses the service envelope. `data` and `result` are both accepted, as are
 * the historical `message` and `msg` aliases.
 */
class ApiEnvelopeParser(private val json: Json) {
    fun parse(body: String): ApiEnvelope? {
        val root = runCatching { json.parseToJsonElement(body) }.getOrNull() as? JsonObject ?: return null
        val code = (root["code"] as? JsonPrimitive)?.intOrNull ?: return null
        val message = ((root["message"] ?: root["msg"]) as? JsonPrimitive)
            ?.contentOrNull
            ?.takeIf { it.isNotBlank() }
        val requestId = (root["request_id"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
        val data = root["data"] ?: root["result"]
        return ApiEnvelope(code = code, message = message, requestId = requestId, data = data)
    }
}

fun JsonElement?.asJsonObjectOrNull(): JsonObject? = this as? JsonObject

fun JsonElement?.asJsonArrayOrNull(): JsonArray? = this as? JsonArray

fun JsonElement?.asStringOrNull(): String? = (this as? JsonPrimitive)?.contentOrNull

fun JsonElement?.isMissing(): Boolean = this == null || this is JsonNull
