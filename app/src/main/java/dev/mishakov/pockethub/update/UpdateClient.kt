package dev.mishakov.pockethub.update

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.net.URL
import javax.net.ssl.HttpsURLConnection

internal data class FeedResult(val releases: List<UpdateRelease>, val cached: Boolean)

internal class UpdateClient(
    private val fetch: suspend () -> String = { fetchFeed() }
) {
    private val gate = Mutex()
    private var lastSuccess: FeedResult? = null
    private var lastChecked = 0L

    suspend fun check(context: Context, force: Boolean = false): FeedResult =
        gate.withLock {
            if (dev.mishakov.pockethub.BuildConfig.SYNC_LAB) return@withLock FeedResult(emptyList(), false)
            val now = android.os.SystemClock.elapsedRealtime()
            lastSuccess?.let {
                if (!force && now - lastChecked < 300_000) return@withLock it.copy(cached = true)
            }
            withContext(Dispatchers.IO) {
                val prefs = context.getSharedPreferences("update_feed", Context.MODE_PRIVATE)
                try {
                    val json = fetch()
                    coroutineContext.ensureActive()
                    val result = FeedResult(ReleaseFeed.parse(json, requireUsableEntries = true), false)
                    prefs.edit().putString("json", json).apply()
                    lastSuccess = result
                    lastChecked = android.os.SystemClock.elapsedRealtime()
                    result
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    val cached = prefs.getString("json", null) ?: throw error
                    FeedResult(ReleaseFeed.parse(cached, requireUsableEntries = true), true)
                }
            }
        }
}

private suspend fun fetchFeed(): String {
    val coroutine = kotlin.coroutines.coroutineContext
    val connection = URL(ReleaseFeed.ADDRESS).openConnection() as HttpsURLConnection
    try {
        connection.connectTimeout = 10_000
        connection.readTimeout = 15_000
        connection.instanceFollowRedirects = false
        require(connection.responseCode == 200) { "HTTP ${connection.responseCode}" }
        return connection.inputStream.use { input ->
            val output = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                coroutine.ensureActive()
                val count = input.read(buffer)
                if (count < 0) break
                require(output.size() + count <= 2 * 1024 * 1024) { "Release feed too large" }
                output.write(buffer, 0, count)
            }
            output.toString("UTF-8")
        }
    } finally {
        connection.disconnect()
    }
}
