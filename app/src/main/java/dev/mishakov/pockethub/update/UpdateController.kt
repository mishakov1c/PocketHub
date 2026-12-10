package dev.mishakov.pockethub.update

import android.content.Context
import android.content.Intent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import java.io.File

internal class UpdateController(
    context: Context,
    private val installed: ReleaseVersion,
    private val client: UpdateClient = UpdateClient(),
    private val fetchApk: suspend (Context, UpdateRelease, (Long) -> Unit) -> File = ApkDownloader::download
) {
    private val app = context.applicationContext
    val preferences = UpdatePreferences(app)
    private val gate = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var downloadJob: Job? = null
    private val mutableState = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val state = mutableState.asStateFlow()

    fun start() {
        scope.launch {
            ApkDownloader.cleanOnStartup(app)
            check()
        }
    }

    fun requestCheck() { scope.launch { check(manual = true) } }

    fun requestChannel(includeBeta: Boolean) { scope.launch { changeChannel(includeBeta) } }

    fun requestDownload() {
        if (downloadJob?.isActive != true) downloadJob = scope.launch { download() }
    }

    fun cancelDownload() { downloadJob?.cancel() }

    suspend fun check(manual: Boolean = false) {
        if (!manual && !preferences.automaticCheck) return
        if (!gate.tryLock()) return
        try {
            refresh(manual = manual)
        } finally {
            gate.unlock()
        }
    }

    suspend fun changeChannel(includeBeta: Boolean) {
        if (!gate.tryLock()) return
        try {
            preferences.includeBeta = includeBeta
            // Remove the old selection even if the new check fails or is cancelled.
            mutableState.value = UpdateState.Idle
            refresh(manual = false, reportFailure = true)
        } finally {
            gate.unlock()
        }
    }

    private suspend fun refresh(manual: Boolean, reportFailure: Boolean = manual) {
        val previous = mutableState.value
        try {
            mutableState.value = UpdateState.Checking
            val feed = client.check(app, force = manual)
            val release = selectUpdate(installed, feed.releases, preferences.includeBeta)
            mutableState.value = if (release == null) {
                UpdateState.Current(feed.cached)
            } else {
                val file = withContext(Dispatchers.IO) {
                    ApkDownloader.verifiedFile(app, release).takeIf { it.isFile }
                }
                if (file == null) UpdateState.Available(release, feed.cached)
                else UpdateState.Ready(release, file, feed.cached)
            }
        } catch (cancelled: CancellationException) {
            mutableState.value = previous
            throw cancelled
        } catch (_: Exception) {
            mutableState.value = if (reportFailure) UpdateState.Failed(UpdateState.Operation.CHECK) else previous
        }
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
            val file = fetchApk(app, release) {
                mutableState.value = UpdateState.Downloading(release, it)
            }
            mutableState.value = UpdateState.Ready(release, file, (previous as? UpdateState.Available)?.cached
                ?: (previous as? UpdateState.Failed)?.cached ?: false)
        } catch (cancelled: CancellationException) {
            mutableState.value = previous
            throw cancelled
        } catch (_: Exception) {
            val release = (mutableState.value as? UpdateState.Downloading)?.release
            mutableState.value = UpdateState.Failed(UpdateState.Operation.DOWNLOAD, release,
                (previous as? UpdateState.Available)?.cached ?: (previous as? UpdateState.Failed)?.cached ?: false)
        } finally { gate.unlock() }
    }

    suspend fun installationIntent(): Intent? {
        if (!gate.tryLock()) return null
        val ready = mutableState.value as? UpdateState.Ready
        try {
            if (ready == null) return null
            if (ready.release.version.beta != null && !preferences.includeBeta) return null
            if (!ApkInstaller.canInstall(app)) return ApkInstaller.permissionIntent(app)
            mutableState.value = UpdateState.PreparingInstallation(ready.release)
            return ApkInstaller.prepare(app, ready.file, ready.release).also {
                mutableState.value = ready
            }
        } catch (cancelled: CancellationException) {
            if (ready != null) mutableState.value = ready
            throw cancelled
        } catch (_: Exception) {
            if (ready != null) {
                withContext(NonCancellable + Dispatchers.IO) { ready.file.delete() }
                mutableState.value = UpdateState.Failed(UpdateState.Operation.INSTALL, ready.release, ready.cached)
            }
            return null
        } finally { gate.unlock() }
    }

    companion object {
        const val RELEASE_PACKAGE = "dev.mishakov.pockethub.release"
        private var instance: UpdateController? = null

        // Called by MainActivity on the main thread. The operations live for the process,
        // while only the explicit launch of the system installer belongs to the Activity.
        fun get(context: Context, versionName: String): UpdateController? {
            if (context.packageName != RELEASE_PACKAGE) return null
            val version = ReleaseVersion.parse(versionName) ?: return null
            return instance ?: UpdateController(context, version).also {
                instance = it
                it.start()
            }
        }
    }
}
