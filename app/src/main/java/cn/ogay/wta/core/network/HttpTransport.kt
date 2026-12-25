package cn.ogay.wta.core.network

import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class HttpResponseData(
    val statusCode: Int,
    val headers: Headers,
    val body: ByteArray,
) {
    fun bodyText(): String = body.toString(Charsets.UTF_8)

    fun requestId(): String? = headers["X-Request-ID"]?.takeIf { it.isNotBlank() }
}

/** Low-level HTTP execution abstraction, injectable for unit tests. */
fun interface HttpTransport {
    suspend fun execute(request: Request): HttpResponseData
}

class OkHttpTransport(private val client: OkHttpClient) : HttpTransport {
    override suspend fun execute(request: Request): HttpResponseData =
        suspendCancellableCoroutine { continuation ->
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) {
                        continuation.resumeWithException(e)
                    }
                }

                override fun onResponse(call: Call, response: Response) {
                    try {
                        response.use { result ->
                            val body = result.body?.bytes() ?: ByteArray(0)
                            if (continuation.isActive) {
                                continuation.resume(HttpResponseData(result.code, result.headers, body))
                            }
                        }
                    } catch (error: Throwable) {
                        if (continuation.isActive) {
                            continuation.resumeWithException(error)
                        }
                    }
                }
            })
        }
}
