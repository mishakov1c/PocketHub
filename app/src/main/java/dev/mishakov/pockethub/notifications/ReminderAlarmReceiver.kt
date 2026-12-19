package dev.mishakov.pockethub.notifications

import android.app.AlarmManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import dev.mishakov.pockethub.data.ReminderDatabase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class ReminderAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == DiagnosticAlarm.ACTION) {
            DiagnosticAlarm.receive(context, intent)
            return
        }
        val validActions = setOf(
            ReminderScheduler.ACTION_ALARM,
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED
        )
        if (intent.action !in validActions) return

        val receivedAt = SystemClock.elapsedRealtime()
        val trace = intent.getLongExtra(DeliveryTrace.EXTRA, 0L).takeIf { it > 0 } ?: DeliveryTrace.fresh()
        if (intent.action == ReminderScheduler.ACTION_ALARM)
            DeliveryJournal.record(context, DeliverySource.ALARM, DeliveryStep.RECEIVE, trace = trace)
        ReminderDiagnostics.record(context, "RECEIVER_ENTER action=${intent.action}")
        ReminderDiagnostics.recordState(context, "RECEIVER_STATE")
        val pending = goAsync()
        val appContext = context.applicationContext
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch(DeliveryTrace.context(trace)) {
            try {
                ReminderDiagnostics.record(appContext, "RECEIVER_IO_START action=${intent.action}")
                if (intent.action == Intent.ACTION_BOOT_COMPLETED || intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
                    runCatching {
                        dev.mishakov.pockethub.sync.ReminderSyncJob.restoreIfConfigured(appContext)
                    }.onFailure { ReminderDiagnostics.record(appContext, "SYNC_RESTORE_FAILED") }
                }
                val database = ReminderDatabase.getInstance(appContext)
                ReminderScheduler(appContext, database.reminderDao(), database.occurrenceDao())
                    .reconcile("broadcast:${intent.action}")
            } catch (cancelled: CancellationException) {
                ReminderDiagnostics.record(appContext, "RECEIVER_CANCELLED action=${intent.action}", cancelled)
                throw cancelled
            } catch (error: Exception) {
                ReminderDiagnostics.record(appContext, "RECEIVER_ERROR action=${intent.action}", error)
                Log.e("PocketHubReminder", "Failed to reconcile after broadcast: " + intent.action, error)
            } finally {
                pending.finish()
                ReminderDiagnostics.record(
                    appContext,
                    "RECEIVER_FINISHED action=${intent.action} durationMs=${SystemClock.elapsedRealtime() - receivedAt}"
                )
            }
        }
    }
}
