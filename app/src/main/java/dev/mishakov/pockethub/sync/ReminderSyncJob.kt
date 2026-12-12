package dev.mishakov.pockethub.sync

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import dev.mishakov.pockethub.data.ReminderDatabase
import kotlinx.coroutines.*

/** Network-constrained background work; Android decides actual execution times. */
class ReminderSyncJob : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val running = mutableMapOf<Int, Job>()

    override fun onStartJob(params: JobParameters): Boolean {
        running[params.jobId] = scope.launch {
            try {
                val cloud = ReminderCloudSync(applicationContext, ReminderDatabase.getInstance(applicationContext))
                if (cloud.configured() && cloud.connected()) {
                    val result = cloud.synchronize()
                    // Continue bounded batches without replacing a running job.
                    if (result.morePending) {
                        running.remove(params.jobId)
                        jobFinished(params, false)
                        android.os.Handler(mainLooper).post { schedulePending(applicationContext) }
                        return@launch
                    }
                }
                running.remove(params.jobId)
                jobFinished(params, false)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                running.remove(params.jobId)
                // Periodic job will retry; the foreground also has its own trigger.
                jobFinished(params, false)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        running.remove(params.jobId)?.cancel()
        return false
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val PERIODIC = 8410
        private const val PENDING = 8411

        private fun scheduler(context: Context) = context.getSystemService(JobScheduler::class.java)

        internal fun schedulePeriodic(context: Context) {
            val scheduler = scheduler(context)
            if (scheduler.getPendingJob(PERIODIC) == null) scheduler.schedule(
                JobInfo.Builder(PERIODIC, ComponentName(context, ReminderSyncJob::class.java))
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setPeriodic(15 * 60_000L)
                    .build()
            )
        }

        internal fun schedulePending(context: Context) {
            val scheduler = scheduler(context)
            if (scheduler.getPendingJob(PENDING) == null) scheduler.schedule(
                JobInfo.Builder(PENDING, ComponentName(context, ReminderSyncJob::class.java))
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setMinimumLatency(5_000L)
                    .build()
            )
        }
    }
}
