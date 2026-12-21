package dev.mishakov.pockethub.sync.transport

import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

internal class SyncHttpStatusException(val status: Int) : IOException("Cloud request failed: HTTP $status")

internal class SyncHttpResponse(val status: Int, val body: String, val etag: String? = null) {
    fun expect(vararg accepted: Int): SyncHttpResponse {
        if (status !in accepted) throw SyncHttpStatusException(status)
        return this
    }
}

internal interface SyncHttp {
    suspend fun request(
        method: String,
        url: HttpUrl,
        authorization: String? = null,
        headers: Map<String, String> = emptyMap(),
        body: String? = null,
        contentType: String = "application/json"
    ): SyncHttpResponse
}

internal suspend fun SyncHttp.trackedRequest(
    method: String, url: HttpUrl, authorization: String? = null,
    headers: Map<String, String> = emptyMap(), body: String? = null,
    contentType: String = "application/json"
): SyncHttpResponse {
    transferCount("requests")
    return request(method, url, authorization, headers, body, contentType)
}

/** Never follow redirects or send authentication outside the explicit request URL. */
internal class OkHttpSyncHttp(
    private val strictUtf8: Boolean = false,
    private val client: Call.Factory = OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .callTimeout(45, TimeUnit.SECONDS)
        .build(),
    private val maxResponseBytes: Long = 8L * 1024 * 1024
) : SyncHttp {
    init { require(maxResponseBytes in 1L..(8L * 1024 * 1024)) }
    override suspend fun request(
        method: String, url: HttpUrl, authorization: String?, headers: Map<String, String>,
        body: String?, contentType: String
    ): SyncHttpResponse = suspendCancellableCoroutine { continuation ->
        require(url.isHttps && url.username.isEmpty() && url.password.isEmpty())
        val request = Request.Builder().url(url).apply {
            authorization?.let { header("Authorization", it) }
            for ((name, value) in headers) header(name, value)
        }.method(method, body?.toRequestBody(contentType.toMediaType())).build()
        val call = client.newCall(request)
        // A JobScheduler stop or failed sibling request must release its socket,
        // rather than keeping the sync gate and radio occupied until timeout.
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                // Do not propagate request URLs (signed links) or payloads into logs.
                continuation.resumeWithException(if (e is java.net.SocketTimeoutException)
                    java.net.SocketTimeoutException("Cloud request timed out")
                else IOException("Cloud request failed"))
            }

            override fun onResponse(call: Call, response: Response) {
                try {
                    val result = response.use {
                        val source = it.body.source()
                        val max = maxResponseBytes
                        if (source.request(max + 1)) throw IOException("Cloud response exceeds limit")
                        SyncHttpResponse(it.code, if (strictUtf8) {
                            source.readByteArray().decodeToString(throwOnInvalidSequence = true)
                        } else source.readUtf8(), it.header("ETag"))
                    }
                    continuation.resume(result)
                } catch (e: IOException) {
                    onFailure(call, e)
                } catch (_: RuntimeException) {
                    continuation.resumeWithException(IllegalArgumentException("Invalid cloud response"))
                }
            }
        })
    }
}
