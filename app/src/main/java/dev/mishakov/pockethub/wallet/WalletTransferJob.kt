package dev.mishakov.pockethub.wallet

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import dev.mishakov.pockethub.modules.PocketHubModule
import java.io.IOException
import kotlinx.coroutines.*

/** Independent best-effort work. Never sends to Wear, starts reminder sync or runs an exact alarm. */
class WalletTransferJob : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val running = mutableMapOf<Int, Job>()

    override fun onStartJob(params: JobParameters): Boolean {
        val app = applicationContext
        if (!allowed(app)) return false
        val id = params.jobId
        val start = editGeneration
        val job = scope.launch(start = CoroutineStart.LAZY) {
            var retry = false
            try {
                walletController(app, WalletStore(app)).sync()
            } catch (e: CancellationException) {
                retry = true
                throw e
            } catch (e: Exception) {
                retry = e is IOException || e is WalletNotConnected
                prefs(app).edit().putBoolean("attention", true).apply()
            } finally {
                if (running[id] === coroutineContext[Job]) {
                    running.remove(id)
                    jobFinished(params, (retry || start != editGeneration) && allowed(app))
                }
            }
        }
        running.put(id, job)?.cancel()
        job.start()
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        running.remove(params.jobId)?.cancel()
        return allowed(applicationContext)
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        internal const val PERIODIC = 8450
        internal const val PENDING = 8451
        private const val INTERVAL = 6 * 60 * 60_000L
        @Volatile private var editGeneration = 0L
        private fun prefs(app: Context) = app.getSharedPreferences("wallet-private-scheduling-1", Context.MODE_PRIVATE)
        private fun allowed(app: Context) = PocketHubModule.isEnabled(app, PocketHubModule.WALLET) &&
            prefs(app).getBoolean("consent", false)

        internal fun completed(app: Context) {
            prefs(app).edit().putLong("last", System.currentTimeMillis())
                .putBoolean("attention", false).apply()
        }
        internal fun attention(app: Context) = prefs(app).getBoolean("attention", false)

        @Synchronized internal fun consent(app: Context, enabled: Boolean) {
            // Scheduling hints are never authority: the encrypted journal and current binding are rechecked.
            prefs(app).edit().putBoolean("consent", enabled).apply()
            restore(app)
        }

        @Synchronized internal fun restore(app: Context) {
            if (allowed(app)) {
                schedule(app, PERIODIC)
                val since = System.currentTimeMillis() - prefs(app).getLong("last", 0L)
                if (since !in 0L until 15 * 60_000L || attention(app)) schedule(app, PENDING)
            } else {
                val jobs = app.getSystemService(JobScheduler::class.java)
                jobs.cancel(PERIODIC)
                jobs.cancel(PENDING)
            }
        }

        @Synchronized internal fun changed(app: Context) {
            editGeneration++
            if (allowed(app)) schedule(app, PENDING)
        }

        private fun schedule(app: Context, id: Int) {
            try {
                val jobs = app.getSystemService(JobScheduler::class.java)
                if (jobs.getPendingJob(id) != null) return
                val builder = JobInfo.Builder(id, ComponentName(app, WalletTransferJob::class.java))
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setPersisted(true)
                    .setBackoffCriteria(60_000L, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
                if (id == PERIODIC) builder.setPeriodic(INTERVAL)
                else builder.setMinimumLatency(15_000L)
                check(jobs.schedule(builder.build()) == JobScheduler.RESULT_SUCCESS)
            } catch (_: RuntimeException) {
                prefs(app).edit().putBoolean("attention", true).apply()
            }
        }
    }
}
