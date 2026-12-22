package dev.mishakov.pockethub.update

import android.content.pm.PackageInfo
import android.content.pm.Signature
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [27])
@Suppress("DEPRECATION")
class ApkIdentityTest {
    private val installed = info("0.12.0-beta.1", 11)
    private val release = UpdateRelease(ReleaseVersion(0, 12, 0, 2), "v0.12.0-beta.2", "", "", 1, "")

    @Test fun acceptsOnlyNewerMatchingPackageVersionAndSigners() {
        ApkIdentity.verify(installed, info("0.12.0-beta.2", 12), release)
        val invalid = listOf(
            info("0.12.0-beta.2", 12).apply { packageName += ".dev" },
            info("0.12.0-beta.3", 12),
            info("0.12.0-beta.2", 11),
            info("0.12.0-beta.2", 12).apply { signatures = arrayOf(Signature("bb")) },
            info("0.12.0-beta.2", 12).apply { signatures = null }
        )
        invalid.forEach { assertThrows(IllegalArgumentException::class.java) {
            ApkIdentity.verify(installed, it, release)
        } }
    }

    private fun info(version: String, code: Int) = PackageInfo().apply {
        packageName = UpdateController.RELEASE_PACKAGE
        versionName = version
        versionCode = code
        signatures = arrayOf(Signature("aa"))
    }
}
