package dev.mishakov.pockethub.update

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import java.io.File

internal object ApkIdentity {
    @Suppress("DEPRECATION")
    fun verify(context: Context, apk: File, release: UpdateRelease) {
        val pm = context.packageManager
        val flags = if (Build.VERSION.SDK_INT >= 28)
            PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
        val installed = pm.getPackageInfo(context.packageName, flags)
        val candidate = requireNotNull(pm.getPackageArchiveInfo(apk.absolutePath, flags)) {
            "Invalid APK"
        }
        verify(installed, candidate, release)
    }

    fun verify(installed: PackageInfo, candidate: PackageInfo, release: UpdateRelease) {
        require(candidate.packageName == installed.packageName) { "Wrong package" }
        val installedVersion = requireNotNull(installed.versionName?.let(ReleaseVersion::parse))
        require(release.version > installedVersion) { "Release is not newer" }
        require(candidate.versionName == release.tag.removePrefix("v")) { "Wrong version" }
        require(versionCode(candidate) > versionCode(installed)) { "APK is not newer" }
        val current = certificates(installed)
        val incoming = certificates(candidate)
        require(current.isNotEmpty() && current == incoming) { "Signing certificate mismatch" }
    }

    @Suppress("DEPRECATION")
    private fun versionCode(info: PackageInfo): Long =
        if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()

    @Suppress("DEPRECATION")
    private fun certificates(info: PackageInfo): Set<String> {
        val signatures = if (Build.VERSION.SDK_INT >= 28)
            info.signingInfo?.apkContentsSigners else info.signatures
        return signatures.orEmpty().map { it.toCharsString() }.toSet()
    }
}
