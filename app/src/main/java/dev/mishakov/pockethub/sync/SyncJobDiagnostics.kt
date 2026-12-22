package dev.mishakov.pockethub.sync

import android.annotation.TargetApi
import android.app.job.JobScheduler
import android.content.Context
import android.os.Build
import dev.mishakov.pockethub.notifications.ReminderDiagnostics

/** Passive snapshots at existing lifecycle events. No polling, network or job changes. */
internal object SyncJobDiagnostics {
    fun record(context: Context, id: Int, onResume: Boolean = false) {
        val snapshot = safely {
            val scheduler = context.getSystemService(JobScheduler::class.java)
            if (onResume && scheduler.getPendingJob(id) == null) return
            reasons(
                Build.VERSION.SDK_INT,
                single = { Api34.current(scheduler, id) },
                current = { Api36.current(scheduler, id) },
                history = { Api36.history(scheduler, id) }
            )
        }
        val at = if (onResume) "resume" else "start"
        ReminderDiagnostics.record(context, "SYNC_JOB_PENDING id=$id at=$at $snapshot")
    }

    // Isolate references to newer platform classes on older Android versions.
    @TargetApi(34)
    private object Api34 {
        fun current(scheduler: JobScheduler, id: Int) = scheduler.getPendingJobReason(id)
    }

    @TargetApi(36)
    private object Api36 {
        fun current(scheduler: JobScheduler, id: Int) = scheduler.getPendingJobReasons(id)

        fun history(scheduler: JobScheduler, id: Int) =
            scheduler.getPendingJobReasonsHistory(id).takeLast(HISTORY_LIMIT).map {
                it.timestampMillis to it.pendingJobReasons
            }
    }

    private const val HISTORY_LIMIT = 5

    internal fun reasons(
        sdk: Int,
        single: () -> Int,
        current: () -> IntArray,
        history: () -> List<Pair<Long, IntArray>>
    ): String = when {
        sdk >= 36 -> {
            val now = safely { labels(current()) }
            val past = safely {
                history().takeLast(HISTORY_LIMIT).joinToString(";") { (time, values) ->
                    "$time:${labels(values)}"
                }.ifEmpty { "none" }
            }
            "now=$now history=$past"
        }
        sdk >= 34 -> "now=${safely { label(single()) }}"
        else -> "unavailable"
    }

    // Never log provider values, exception messages or other app/job metadata.
    private inline fun safely(block: () -> String): String = try {
        block()
    } catch (_: Exception) {
        "unavailable"
    } catch (_: LinkageError) {
        "unavailable"
    }

    private fun labels(values: IntArray) =
        values.joinToString(",", limit = 6, transform = ::label).ifEmpty { "none" }

    internal fun label(reason: Int) = when (reason) {
        JobScheduler.PENDING_JOB_REASON_APP -> "app"
        JobScheduler.PENDING_JOB_REASON_APP_STANDBY -> "standby"
        JobScheduler.PENDING_JOB_REASON_BACKGROUND_RESTRICTION -> "background-restricted"
        JobScheduler.PENDING_JOB_REASON_CONSTRAINT_BATTERY_NOT_LOW -> "low-battery"
        JobScheduler.PENDING_JOB_REASON_CONSTRAINT_CHARGING -> "charging"
        JobScheduler.PENDING_JOB_REASON_CONSTRAINT_CONNECTIVITY -> "connectivity"
        JobScheduler.PENDING_JOB_REASON_CONSTRAINT_DEVICE_IDLE -> "idle-constraint"
        JobScheduler.PENDING_JOB_REASON_CONSTRAINT_MINIMUM_LATENCY -> "min-latency"
        JobScheduler.PENDING_JOB_REASON_CONSTRAINT_STORAGE_NOT_LOW -> "low-storage"
        JobScheduler.PENDING_JOB_REASON_DEVICE_STATE -> "device-state"
        JobScheduler.PENDING_JOB_REASON_EXECUTING -> "executing"
        JobScheduler.PENDING_JOB_REASON_INVALID_JOB_ID -> "not-scheduled"
        JobScheduler.PENDING_JOB_REASON_JOB_SCHEDULER_OPTIMIZATION -> "scheduler"
        JobScheduler.PENDING_JOB_REASON_QUOTA -> "quota"
        JobScheduler.PENDING_JOB_REASON_UNDEFINED -> "undefined"
        JobScheduler.PENDING_JOB_REASON_USER -> "user"
        else -> "code-$reason"
    }
}
