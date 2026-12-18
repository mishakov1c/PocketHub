package dev.mishakov.pockethub.update

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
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
        check(!dev.mishakov.pockethub.BuildConfig.SYNC_LAB) { "Updates are disabled in Sync Lab" }
        val destination = verifiedFile(context, release)
        var stored = false
        try {
            withContext(Dispatchers.IO) {
                val directory = requireNotNull(destination.parentFile)
                require(directory.isDirectory || directory.mkdirs())
                val partial = File.createTempFile("download-", ".apk", directory)
                try {
                    downloadInto(partial, release, progress)
                    coroutineContext.ensureActive()
                    ApkIdentity.verify(context, partial, release)
                    coroutineContext.ensureActive()
                    require(partial.renameTo(destination)) { "Cannot store verified APK" }
                    stored = true
                    destination
                } finally {
                    partial.delete()
                }
            }
        } catch (error: CancellationException) {
            if (stored) withContext(NonCancellable + Dispatchers.IO) { destination.delete() }
            throw error
        }
    }

    private suspend fun downloadInto(partial: File, release: UpdateRelease, progress: (Long) -> Unit) {
        val coroutine = kotlin.coroutines.coroutineContext
        var url = URL(release.url)
        require(url.host == "github.com")
        repeat(6) {
            coroutine.ensureActive()
            require(url.protocol == "https" && url.host in hosts &&
                url.userInfo == null && url.port in listOf(-1, 443))
            val connection = url.openConnection() as HttpsURLConnection
            try {
                connection.instanceFollowRedirects = false
                connection.connectTimeout = 15_000
                connection.readTimeout = 30_000
                when (val status = connection.responseCode) {
                    301, 302, 303, 307, 308 -> {
                        url = URL(url, requireNotNull(connection.getHeaderField("Location")))
                    }
                    200 -> {
                        connection.inputStream.use {
                            ApkIntegrity.copyVerified(it, partial, release, progress) { coroutine.ensureActive() }
                        }
                        return
                    }
                    else -> error("APK download HTTP $status")
                }
            } finally {
                connection.disconnect()
            }
        }
        error("Too many redirects")
    }

    fun verifiedFile(context: Context, release: UpdateRelease): File =
        File(context.cacheDir, "updates/verified-${release.sha256}.apk")

    suspend fun cleanOnStartup(context: Context) = gate.withLock {
        withContext(Dispatchers.IO) {
            val expiry = System.currentTimeMillis() - 7 * 24 * 60 * 60 * 1000L
            File(context.cacheDir, "updates").listFiles().orEmpty().forEach { file ->
                if (file.name.startsWith("download-") ||
                    (file.name.startsWith("verified-") && file.lastModified() < expiry)
                ) file.delete()
            }
        }
    }
}
