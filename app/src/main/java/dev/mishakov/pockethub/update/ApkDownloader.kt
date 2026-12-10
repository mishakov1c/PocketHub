package dev.mishakov.pockethub.update

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.net.URL
import javax.net.ssl.HttpsURLConnection

internal object ApkDownloader {
    private val gate = Mutex()
    private val hosts = setOf("github.com", "release-assets.githubusercontent.com",
        "objects.githubusercontent.com")

    suspend fun download(context: Context, release: UpdateRelease,
                         progress: (Long) -> Unit = {}): File = gate.withLock {
        withContext(Dispatchers.IO) {
            val directory = File(context.cacheDir, "updates")
            require(directory.isDirectory || directory.mkdirs())
            val partial = File.createTempFile("download-", ".apk", directory)
            try {
                var url = URL(release.url)
                require(url.host == "github.com")
                var completed = false
                for (attempt in 0..5) {
                    coroutineContext.ensureActive()
                    require(url.protocol == "https" && url.host in hosts &&
                        url.userInfo == null && url.port in listOf(-1, 443))
                    val connection = url.openConnection() as HttpsURLConnection
                    try {
                        connection.instanceFollowRedirects = false
                        connection.connectTimeout = 15_000
                        connection.readTimeout = 30_000
                        when (connection.responseCode) {
                            301, 302, 303, 307, 308 -> {
                                url = URL(url, requireNotNull(connection.getHeaderField("Location")))
                            }
                            200 -> {
                                connection.inputStream.use {
                                    ApkIntegrity.copyVerified(it, partial, release, progress) {
                                        coroutineContext.ensureActive()
                                    }
                                }
                                completed = true
                            }
                            else -> error("APK download HTTP ${connection.responseCode}")
                        }
                    } finally {
                        connection.disconnect()
                    }
                    if (completed) break
                }
                require(completed) { "Too many redirects" }
                coroutineContext.ensureActive()
                ApkIdentity.verify(context, partial, release)
                val destination = File(directory, "verified-${java.util.UUID.randomUUID()}.apk")
                require(partial.renameTo(destination)) { "Cannot store verified APK" }
                destination
            } finally {
                partial.delete()
            }
        }
    }
}
