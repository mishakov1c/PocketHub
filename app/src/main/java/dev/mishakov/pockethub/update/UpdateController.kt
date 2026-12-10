package dev.mishakov.pockethub.update

import android.content.Context
import android.content.Intent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex

internal class UpdateController(context: Context, private val installed: ReleaseVersion) {
    private val app = context.applicationContext
    val preferences = UpdatePreferences(app)
    private val gate = Mutex()
    private val mutableState = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val state = mutableState.asStateFlow()

    suspend fun check(manual: Boolean = false) {
        if (!manual && !preferences.automaticCheck) return
        if (!gate.tryLock()) return
        val previous = mutableState.value
        try {
            mutableState.value = UpdateState.Checking
            val feed = UpdateClient.check(app, force = manual)
            val release = selectUpdate(installed, feed.releases, preferences.includeBeta)
            mutableState.value = if (release == null) UpdateState.Current(feed.cached)
                else UpdateState.Available(release, feed.cached)
        } catch (cancelled: CancellationException) {
            mutableState.value = previous
            throw cancelled
        } catch (_: Exception) {
            mutableState.value = if (manual) UpdateState.Failed(UpdateState.Operation.CHECK) else previous
        } finally { gate.unlock() }
    }

    suspend fun download() {
        if (!gate.tryLock()) return
        val previous = mutableState.value
        try {
            val release = when (previous) {
                is UpdateState.Available -> previous.release
                is UpdateState.Failed -> previous.release ?: return
                else -> return
            }
            if (release.version <= installed || (!preferences.includeBeta && release.version.beta != null)) return
            mutableState.value = UpdateState.Downloading(release, 0)
            val file = ApkDownloader.download(app, release) {
                mutableState.value = UpdateState.Downloading(release, it)
            }
            mutableState.value = UpdateState.Ready(release, file)
        } catch (cancelled: CancellationException) {
            mutableState.value = previous
            throw cancelled
        } catch (_: Exception) {
            val release = (mutableState.value as? UpdateState.Downloading)?.release
            mutableState.value = UpdateState.Failed(UpdateState.Operation.DOWNLOAD, release)
        } finally { gate.unlock() }
    }

    suspend fun installationIntent(): Intent? {
        if (!gate.tryLock()) return null
        val ready = mutableState.value as? UpdateState.Ready
        try {
            if (ready == null) return null
            if (!ApkInstaller.canInstall(app)) return ApkInstaller.permissionIntent(app)
            mutableState.value = UpdateState.PreparingInstallation(ready.release)
            return ApkInstaller.prepare(app, ready.file, ready.release).also {
                mutableState.value = ready
            }
        } catch (cancelled: CancellationException) {
            if (ready != null) mutableState.value = ready
            throw cancelled
        } catch (_: Exception) {
            mutableState.value = UpdateState.Failed(UpdateState.Operation.INSTALL, ready?.release)
            return null
        } finally { gate.unlock() }
    }
}
