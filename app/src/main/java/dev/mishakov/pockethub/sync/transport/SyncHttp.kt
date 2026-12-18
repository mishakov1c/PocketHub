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

internal class SyncHttpResponse(val status: Int, val body: String) {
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

/** Never follow redirects or send authentication outside the explicit request URL. */
internal class OkHttpSyncHttp(
    private val strictUtf8: Boolean = false,
    private val client: Call.Factory = OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .apply { if (dev.mishakov.pockethub.BuildConfig.SYNC_LAB) proxy(java.net.Proxy.NO_PROXY) }
        .callTimeout(45, TimeUnit.SECONDS)
        .build(),
    private val maxResponseBytes: Long = 8L * 1024 * 1024
) : SyncHttp {
    override suspend fun request(
        method: String, url: HttpUrl, authorization: String?, headers: Map<String, String>,
        body: String?, contentType: String
    ): SyncHttpResponse = suspendCancellableCoroutine { continuation ->
        require(url.isHttps && url.username.isEmpty() && url.password.isEmpty())
        if (dev.mishakov.pockethub.BuildConfig.SYNC_LAB) SyncLabPolicy.requireRequest(url, authorization, headers)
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
                else if (dev.mishakov.pockethub.BuildConfig.SYNC_LAB)
                    IOException("Sync Lab request failed: " + method + "/" + e.javaClass.simpleName +
                        "/" + when {
                            e.message?.contains("unexpected end of stream", ignoreCase = true) == true -> "end-of-stream"
                            e.message?.contains("hostname", ignoreCase = true) == true -> "hostname"
                            e.message?.contains("trust anchor", ignoreCase = true) == true -> "trust-anchor"
                            e.message?.contains("canceled", ignoreCase = true) == true -> "cancelled"
                            e.message?.contains("protocol", ignoreCase = true) == true -> "protocol"
                            else -> "unknown"
                        } + "/" + (e.cause?.javaClass?.simpleName ?: "no-cause"))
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
                        } else source.readUtf8())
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
