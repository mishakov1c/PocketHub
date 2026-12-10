package dev.mishakov.pockethub.update

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.net.URL
import javax.net.ssl.HttpsURLConnection

internal data class FeedResult(val releases: List<UpdateRelease>, val cached: Boolean)

internal object UpdateClient {
    private val gate = Mutex()
    private const val MAX_FEED = 2 * 1024 * 1024
    private var lastSuccess: FeedResult? = null
    private var lastChecked = 0L

    suspend fun check(context: Context, force: Boolean = false): FeedResult =
        gate.withLock {
            val now = android.os.SystemClock.elapsedRealtime()
            lastSuccess?.let {
                if (!force && now - lastChecked < 300_000) return@withLock it
            }
            withContext(Dispatchers.IO) {
                val prefs = context.getSharedPreferences("update_feed", Context.MODE_PRIVATE)
                try {
                    val connection = URL(ReleaseFeed.ADDRESS).openConnection() as HttpsURLConnection
                    val json = try {
                        connection.connectTimeout = 10_000
                        connection.readTimeout = 15_000
                        connection.instanceFollowRedirects = false
                        require(connection.responseCode == 200) { "HTTP ${connection.responseCode}" }
                        connection.inputStream.use { input ->
                            val output = java.io.ByteArrayOutputStream()
                            val buffer = ByteArray(8192)
                            while (true) {
                                val count = input.read(buffer)
                                if (count < 0) break
                                require(output.size() + count <= MAX_FEED) { "Release feed too large" }
                                output.write(buffer, 0, count)
                            }
                            output.toString("UTF-8")
                        }
                    } finally {
                        connection.disconnect()
                    }
                    val result = FeedResult(ReleaseFeed.parse(json), false)
                    prefs.edit().putString("json", json).apply()
                    lastSuccess = result
                    lastChecked = android.os.SystemClock.elapsedRealtime()
                    result
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    val cached = prefs.getString("json", null) ?: throw error
                    FeedResult(ReleaseFeed.parse(cached), true)
                }
            }
        }
}
