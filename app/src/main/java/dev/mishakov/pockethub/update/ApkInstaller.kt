package dev.mishakov.pockethub.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File

internal object ApkInstaller {
    fun canInstall(context: Context): Boolean =
        context.packageManager.canRequestPackageInstalls()

    fun permissionIntent(context: Context): Intent =
        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:" + context.packageName))

    suspend fun prepare(context: Context, file: File, release: UpdateRelease): Intent =
        withContext(Dispatchers.IO) {
            require(canInstall(context)) { "Installation permission required" }
            val directory = File(context.cacheDir, "updates").canonicalFile
            val apk = file.canonicalFile
            require(apk.parentFile == directory && apk.name.startsWith("verified-") &&
                apk.extension == "apk")
            ApkIntegrity.verify(apk, release) { coroutineContext.ensureActive() }
            ApkIdentity.verify(context, apk, release)
            coroutineContext.ensureActive()
            val uri = FileProvider.getUriForFile(context, context.packageName + ".updates", apk)
            Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
}
