package dev.mishakov.pockethub.update

import java.io.File
import java.io.InputStream
import java.security.MessageDigest

internal object ApkIntegrity {
    fun verify(file: File, release: UpdateRelease, checkCancelled: () -> Unit = {}) {
        require(release.size in 1L..ReleaseFeed.MAX_APK_BYTES)
        require(file.isFile && file.length() == release.size) { "APK size mismatch" }
        val digest = MessageDigest.getInstance("SHA-256")
        var total = 0L
        file.inputStream().use { input ->
            val buffer = ByteArray(32768)
            while (true) {
                checkCancelled()
                val count = input.read(buffer)
                if (count < 0) break
                total += count
                require(total <= release.size)
                digest.update(buffer, 0, count)
            }
        }
        require(total == release.size)
        require(digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
            .equals(release.sha256, ignoreCase = true)) { "APK SHA-256 mismatch" }
    }

    fun copyVerified(input: InputStream, destination: File, release: UpdateRelease,
                     progress: (Long) -> Unit = {}, checkCancelled: () -> Unit = {}) {
        require(release.size in 1L..ReleaseFeed.MAX_APK_BYTES)
        val digest = MessageDigest.getInstance("SHA-256")
        var total = 0L
        try {
            destination.outputStream().use { output ->
                val buffer = ByteArray(32768)
                while (true) {
                    checkCancelled()
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    require(total <= release.size) { "APK exceeds expected size" }
                    digest.update(buffer, 0, count)
                    output.write(buffer, 0, count)
                    progress(total)
                }
            }
            require(total == release.size) { "Incomplete APK" }
            require(digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
                .equals(release.sha256, ignoreCase = true)) { "APK SHA-256 mismatch" }
        } catch (error: Exception) {
            destination.delete()
            throw error
        }
    }
}
