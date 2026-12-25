package cn.ogay.wta.core.data

import cn.ogay.wta.core.network.ApiClient
import cn.ogay.wta.core.network.ApiError
import cn.ogay.wta.core.network.ApiErrorKind
import cn.ogay.wta.core.network.ApiResult
import cn.ogay.wta.core.network.RequestAuth
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** REST room lifecycle routes. Leaving is performed over the room socket. */
interface RoomApi {
    suspend fun createRoom(): ApiResult<String?>

    suspend fun joinRoom(roomNo: String): ApiResult<Unit>

    suspend fun randomJoin(): ApiResult<String?>

    suspend fun setPublic(roomNo: String, isPublic: Boolean): ApiResult<Unit>
}

class KuroRoomApi(
    private val apiClient: ApiClient,
) : RoomApi {
    override suspend fun createRoom(): ApiResult<String?> =
        roomNoResult(apiClient.post(PATH_ROOMS, EMPTY_BODY, RequestAuth.Session))

    override suspend fun joinRoom(roomNo: String): ApiResult<Unit> =
        apiClient.post(PATH_JOIN, buildJsonObject { put("room_no", roomNo) }, RequestAuth.Session)
            .toUnit()

    override suspend fun randomJoin(): ApiResult<String?> =
        roomNoResult(apiClient.post(PATH_RANDOM_JOIN, EMPTY_BODY, RequestAuth.Session))

    override suspend fun setPublic(roomNo: String, isPublic: Boolean): ApiResult<Unit> =
        apiClient.post(
            PATH_PUBLIC,
            buildJsonObject {
                put("room_no", roomNo)
                put("is_public", isPublic)
            },
            RequestAuth.Session,
        ).toUnit()

    private fun roomNoResult(result: ApiResult<JsonElement?>): ApiResult<String?> =
        when (result) {
            is ApiResult.Failure -> result
            is ApiResult.Success -> {
                val roomNo = RoomProtocol.roomNoOf(result.value)
                if (roomNo.isNullOrBlank()) {
                    ApiResult.Failure(
                        ApiError(
                            kind = ApiErrorKind.PARSE,
                            detail = "房间响应缺少房间号",
                        ),
                    )
                } else {
                    ApiResult.Success(roomNo)
                }
            }
        }

    private fun ApiResult<JsonElement?>.toUnit(): ApiResult<Unit> = when (this) {
        is ApiResult.Failure -> this
        is ApiResult.Success -> ApiResult.Success(Unit)
    }

    companion object {
        const val PATH_ROOMS = "/api/frontend/rooms"
        const val PATH_JOIN = "/api/frontend/rooms/join"
        const val PATH_RANDOM_JOIN = "/api/frontend/rooms/random-join"
        const val PATH_PUBLIC = "/api/frontend/rooms/public"
        private val EMPTY_BODY = buildJsonObject { }
    }
}
