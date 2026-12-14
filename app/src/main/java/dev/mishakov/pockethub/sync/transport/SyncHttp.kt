package dev.mishakov.pockethub.sync.transport

import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

internal class SyncHttpResponse(val status: Int, val body: String) {
    fun expect(vararg accepted: Int): SyncHttpResponse {
        if (status !in accepted) throw IOException("Cloud request failed: HTTP $status")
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
internal class OkHttpSyncHttp(private val strictUtf8: Boolean = false) : SyncHttp {
    private val client = OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .callTimeout(45, TimeUnit.SECONDS)
        .build()

    override suspend fun request(
        method: String, url: HttpUrl, authorization: String?, headers: Map<String, String>,
        body: String?, contentType: String
    ): SyncHttpResponse = withContext(Dispatchers.IO) {
        require(url.isHttps && url.username.isEmpty() && url.password.isEmpty())
        val request = Request.Builder().url(url).apply {
            authorization?.let { header("Authorization", it) }
            for ((name, value) in headers) header(name, value)
        }.method(method, body?.toRequestBody(contentType.toMediaType())).build()
        try {
            client.newCall(request).execute().use { response ->
                val responseBody = response.body
                // Avoid unbounded allocations from unexpected HTML or data.
                val source = responseBody.source()
                val max = 8L * 1024 * 1024
                if (source.request(max + 1)) throw IOException("Cloud response exceeds limit")
                SyncHttpResponse(response.code, if (strictUtf8) {
                    source.readByteArray().decodeToString(throwOnInvalidSequence = true)
                } else source.readUtf8())
            }
        } catch (_: java.net.SocketTimeoutException) {
            throw java.net.SocketTimeoutException("Cloud request timed out")
        } catch (_: IOException) {
            // Do not propagate request URLs (signed links) or payloads into logs.
            throw IOException("Cloud request failed")
        }
    }
}
