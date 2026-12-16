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
        if (!mayRun(context, id)) {
            ReminderDiagnostics.recordState(context, "SYNC_JOB_CALLBACK id=$id accepted=false reason=auto-disabled")
            return false
        }
        ReminderDiagnostics.recordState(context, "SYNC_JOB_CALLBACK id=$id accepted=true")
        val signal = conflictSignal()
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
                    finishPass(context, id, signal, true) {
                        ReminderDiagnostics.recordState(context, "SYNC_JOB_FINISHED id=$id reason=cancelled retry=$it")
                        jobFinished(params, it)
                    }
                }
                throw cancelled
            } catch (error: Exception) {
                retry = SyncHealth.retryable(error)
                ReminderDiagnostics.recordState(context, "SYNC_JOB_ERROR id=$id retry=$retry")
            }
            if (running[id] === coroutineContext[Job]) {
                running.remove(id)
                finishPass(context, id, signal, retry) {
                    ReminderDiagnostics.recordState(context, "SYNC_JOB_FINISHED id=$id retry=$it")
                    jobFinished(params, it)
                }
            }
        }
        running.put(id, job)?.cancel()
        job.start()
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        running.remove(params.jobId)?.cancel()
        val reason = if (Build.VERSION.SDK_INT >= 31) params.stopReason else -1
        val retry = mayRun(applicationContext, params.jobId)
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
        internal const val CONFLICT_DELIVERY = 8413
        private var conflictGeneration = 0L

        private fun mayRun(context: Context, id: Int) =
            id == CONFLICT_DELIVERY || SyncHealth.enabled(context)

        @Synchronized private fun conflictSignal() = conflictGeneration

        @Synchronized private fun finishPass(
            context: Context, id: Int, signal: Long, retry: Boolean, finish: (Boolean) -> Unit
        ) {
            // A choice can commit after an already-running worker computed its
            // last outbox count. Do not let that finish swallow the new wake.
            finish(mayRun(context, id) && (retry ||
                (id == CONFLICT_DELIVERY && signal != conflictGeneration)))
        }

        @Synchronized internal fun scheduleConflictDelivery(context: Context): Boolean {
            conflictGeneration++
            return enqueue(context, CONFLICT_DELIVERY)
        }

        @Synchronized internal fun cancelConflictDelivery(context: Context) {
            scheduler(context).cancel(CONFLICT_DELIVERY)
        }
        private const val PERIOD_MS = 15 * 60_000L
        private const val OPPORTUNITY = "window_requested_at"

        /** Return Android's retry decision. No activity, foreground poll or implicit first sync. */
        internal suspend fun runPass(
            context: Context, id: Int, cloud: ReminderCloudSync, opportunity: Boolean = false
        ): Boolean {
            if (id == CONFLICT_DELIVERY) return cloud.deliverConflictChoices()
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
        internal fun scheduleFollowUp(context: Context) {
            enqueue(context, FOLLOW_UP)
            // One filtered snapshot on leaving the Activity: don't re-arm jobs
            // or expose the provider, folder, account or reminder contents.
            runCatching {
                val scheduler = scheduler(context)
                val periodic = scheduler.getPendingJob(PERIODIC) != null
                val pending = scheduler.getPendingJob(PENDING) != null
                val followUp = scheduler.getPendingJob(FOLLOW_UP) != null
                ReminderDiagnostics.recordState(context,
                    "SYNC_JOB_HOME auto=${SyncHealth.enabled(context)} periodic=$periodic pending=$pending followUp=$followUp")
            }
        }

        @Synchronized private fun enqueue(context: Context, id: Int, opportunity: Boolean = false): Boolean {
            if (!mayRun(context, id)) return false
            return try {
                val scheduler = scheduler(context)
                val old = scheduler.getPendingJob(id)
                if (old != null && old.isPersisted) return id == CONFLICT_DELIVERY
                val builder = JobInfo.Builder(id, ComponentName(context, ReminderSyncJob::class.java))
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setPersisted(true)
                    .setBackoffCriteria(60_000L, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
                when (id) {
                    PERIODIC -> builder.setPeriodic(PERIOD_MS)
                    FOLLOW_UP -> builder.setMinimumLatency(5 * 60_000L)
                    CONFLICT_DELIVERY -> builder.setMinimumLatency(0L)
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
