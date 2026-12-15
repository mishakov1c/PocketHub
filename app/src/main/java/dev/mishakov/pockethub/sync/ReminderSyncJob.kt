package dev.mishakov.pockethub.sync

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.Build
import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.notifications.ReminderDiagnostics
import kotlinx.coroutines.*

/** Best effort: Android may defer network jobs during idle or under battery restrictions. */
class ReminderSyncJob : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val running = mutableMapOf<Int, Job>()

    override fun onStartJob(params: JobParameters): Boolean {
        val context = applicationContext
        val id = params.jobId
        if (!SyncHealth.enabled(context)) return false
        val job = scope.launch(start = CoroutineStart.LAZY) {
            var retry = false
            try {
                retry = withContext(Dispatchers.IO) {
                    runPass(context, id, ReminderCloudSync(context, ReminderDatabase.getInstance(context)),
                        params.extras.getBoolean(OPPORTUNITY))
                }
            } catch (cancelled: CancellationException) {
                if (running[id] === coroutineContext[Job]) {
                    running.remove(id)
                    // onStopJob removes its own entry and returns the retry decision.
                    jobFinished(params, SyncHealth.enabled(context))
                }
                throw cancelled
            } catch (error: Exception) {
                retry = SyncHealth.retryable(error)
            }
            if (running[id] === coroutineContext[Job]) {
                running.remove(id)
                jobFinished(params, retry && SyncHealth.enabled(context))
            }
        }
        running.put(id, job)?.cancel()
        job.start()
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        running.remove(params.jobId)?.cancel()
        val reason = if (Build.VERSION.SDK_INT >= 31) params.stopReason else -1
        val retry = SyncHealth.enabled(applicationContext)
        ReminderDiagnostics.recordState(this, "SYNC_JOB_STOP id=${params.jobId} reason=$reason retry=$retry")
        return retry
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        internal const val PERIODIC = 8410
        internal const val PENDING = 8411
        private const val FOLLOW_UP = 8412
        private const val PERIOD_MS = 15 * 60_000L
        private const val OPPORTUNITY = "window_requested_at"

        /** Return Android's retry decision. No activity, foreground poll or implicit first sync. */
        internal suspend fun runPass(
            context: Context, id: Int, cloud: ReminderCloudSync, opportunity: Boolean = false
        ): Boolean {
            if (!SyncHealth.enabled(context)) return false
            SyncHealth.prefs(context).edit().putLong(SyncHealth.BACKGROUND, System.currentTimeMillis()).apply()
            ReminderDiagnostics.recordState(context, "SYNC_JOB_START id=$id window=$opportunity")
            SyncJobDiagnostics.record(context, id)
            if (!cloud.connected()) {
                ReminderDiagnostics.record(context, "SYNC_JOB_UNBOUND id=$id")
                return false
            }
            if (!cloud.configured()) {
                ReminderDiagnostics.record(context, "SYNC_JOB_CONFIG_UNAVAILABLE id=$id")
                return SyncHealth.enabled(context)
            }
            return SyncHealth.enabled(context) &&
                cloud.synchronizeAutomatically(id, opportunity).morePending
        }

        /** Do not depend on an immediate Keystore unlock during process startup or boot. */
        internal fun restoreIfConfigured(context: Context) {
            if (SyncHealth.enabled(context) && AndroidSyncConfigSource(context).savedProvider() != null)
                restore(context)
        }

        internal fun recentlySynced(context: Context, now: Long = System.currentTimeMillis()): Boolean =
            recent(now, SyncHealth.prefs(context).getLong(SyncHealth.LAST, 0L))

        private fun recent(now: Long, last: Long) = last > 0 && now - last in 0 until PERIOD_MS

        // Implicit system broadcasts are only an opportunity while the process exists.
        // Never replace a scheduled/active upload or reset its backoff. The JobScheduler
        // network constraint, OS quotas and the user's pause switch still govern the pass.
        @Synchronized internal fun requestCatchUp(
            context: Context, signal: SyncWindow.Signal, now: Long = System.currentTimeMillis()
        ) {
            if (!SyncHealth.enabled(context) || SyncHealth.running ||
                AndroidSyncConfigSource(context).savedProvider() == null || recentlySynced(context, now)) return
            val prefs = SyncHealth.prefs(context)
            if (recent(now, prefs.getLong(OPPORTUNITY, 0L))) return
            if (enqueue(context, PENDING, opportunity = true)) {
                prefs.edit().putLong(OPPORTUNITY, now).apply()
                ReminderDiagnostics.recordState(context, "SYNC_WINDOW_REQUEST signal=$signal id=$PENDING")
            }
        }

        private fun scheduler(context: Context) = context.getSystemService(JobScheduler::class.java)

        internal fun recordOnResume(context: Context) {
            if (!SyncHealth.enabled(context) || AndroidSyncConfigSource(context).savedProvider() == null) return
            for (id in listOf(PERIODIC, PENDING, FOLLOW_UP))
                SyncJobDiagnostics.record(context, id, onResume = true)
        }

        @Synchronized internal fun setEnabled(context: Context, enabled: Boolean) {
            SyncHealth.prefs(context).edit().putBoolean(SyncHealth.AUTO, enabled).apply()
            val app = context.applicationContext as? dev.mishakov.pockethub.HubApplication
            if (enabled) {
                restore(context)
                if (AndroidSyncConfigSource(context).savedProvider() != null) app?.startSyncObserver()
            } else {
                app?.stopSyncObserver()
                for (id in listOf(PERIODIC, PENDING, FOLLOW_UP)) scheduler(context).cancel(id)
            }
        }

        internal fun restore(context: Context) {
            schedulePeriodic(context)
            schedulePending(context)
        }

        internal fun schedulePeriodic(context: Context) { enqueue(context, PERIODIC) }
        internal fun schedulePending(context: Context) { enqueue(context, PENDING) }
        // One catch-up after the user leaves the app, not an endless polling loop.
        internal fun scheduleFollowUp(context: Context) { enqueue(context, FOLLOW_UP) }

        @Synchronized private fun enqueue(context: Context, id: Int, opportunity: Boolean = false): Boolean {
            if (!SyncHealth.enabled(context)) return false
            return try {
                val scheduler = scheduler(context)
                val old = scheduler.getPendingJob(id)
                if (old != null && old.isPersisted) return false
                val builder = JobInfo.Builder(id, ComponentName(context, ReminderSyncJob::class.java))
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setPersisted(true)
                    .setBackoffCriteria(60_000L, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
                when (id) {
                    PERIODIC -> builder.setPeriodic(PERIOD_MS)
                    FOLLOW_UP -> builder.setMinimumLatency(5 * 60_000L)
                    else -> if (opportunity) {
                        builder.setExtras(android.os.PersistableBundle().apply { putBoolean(OPPORTUNITY, true) })
                    } else builder.setMinimumLatency(5_000L)
                }
                check(scheduler.schedule(builder.build()) == JobScheduler.RESULT_SUCCESS)
                ReminderDiagnostics.record(context, "SYNC_JOB_SCHEDULED id=$id")
                true
            } catch (error: Exception) {
                ReminderDiagnostics.record(context, "SYNC_JOB_REJECTED id=$id type=${error.javaClass.simpleName}")
                SyncHealth.failed(context, error)
                false
            }
        }
    }
}
