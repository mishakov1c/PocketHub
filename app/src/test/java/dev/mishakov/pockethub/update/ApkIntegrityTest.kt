package dev.mishakov.pockethub.update

import java.security.MessageDigest
import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ApkIntegrityTest {
    @get:Rule val folder = TemporaryFolder()
    private val bytes = "APK test payload".toByteArray()
    private val hash = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 255) }
    private val release = UpdateRelease(ReleaseVersion(0, 12, 0, 2),
        "v0.12.0-beta.2", "", "", bytes.size.toLong(), hash)

    @Test fun validDownloadReportsProgress() {
        val file = folder.newFile()
        val progress = mutableListOf<Long>()
        ApkIntegrity.copyVerified(bytes.inputStream(), file, release, { progress.add(it) })
        assertArrayEquals(bytes, file.readBytes())
        assertEquals(bytes.size.toLong(), progress.last())
    }

    @Test fun rejectsWrongHashAndSize() {
        for (invalid in listOf(release.copy(sha256 = "0".repeat(64)),
            release.copy(size = release.size + 1), release.copy(size = release.size - 1))) {
            val file = folder.newFile()
            assertTrue(runCatching { ApkIntegrity.copyVerified(bytes.inputStream(), file, invalid) }.isFailure)
            assertFalse(file.exists())
        }
    }

    @Test fun cancellationRemovesPartialFile() {
        val file = folder.newFile()
        val result = runCatching {
            ApkIntegrity.copyVerified(bytes.inputStream(), file, release,
                checkCancelled = { throw CancellationException() })
        }
        assertTrue(result.exceptionOrNull() is CancellationException)
        assertFalse(file.exists())
    }
    @Test fun cachedFileIsRevalidated() {
        val file = folder.newFile()
        file.writeBytes(bytes)
        ApkIntegrity.verify(file, release)
        val modified = bytes.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() }
        file.writeBytes(modified)
        assertTrue(runCatching { ApkIntegrity.verify(file, release) }.isFailure)
        file.writeBytes(bytes + byteArrayOf(0))
        assertTrue(runCatching { ApkIntegrity.verify(file, release) }.isFailure)
        file.delete()
        assertTrue(runCatching { ApkIntegrity.verify(file, release) }.isFailure)
    }
}
