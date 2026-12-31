package dev.mishakov.pockethub.notifications

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.model.ReminderDates
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Executes a notification action that needs no additional choice. Actions that
 * need an interval, a date/time or a skip scope open MainActivity instead.
 */
class ReminderActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        if (action != ReminderNotifications.ACTION_SKIP) return
        val seriesId = intent.getStringExtra(ReminderNotifications.EXTRA_SERIES_ID).orEmpty()
        val slots = intent.getStringArrayListExtra(ReminderNotifications.EXTRA_OCCURRENCE_SLOTS)
            ?.filter { it.isNotBlank() }
            .orEmpty()
        // A pre-upgrade broadcast can still contain a coincidence group.
        // Never execute an ambiguous single action; the updated notification
        // opens the exact-cycle chooser instead.
        if (seriesId.isBlank() || slots.size != 1) return
        val effective = intent.getStringExtra(ReminderNotifications.EXTRA_EFFECTIVE_SLOT)
        if (ReminderDates.parseStorage(effective) == null) return
        val pending = goAsync()
        val appContext = context.applicationContext
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                val database = ReminderDatabase.getInstance(appContext)
                val controller = ReminderOccurrenceController(appContext, database)
                controller.skip(seriesId, slots, effective, intent.getStringExtra(ReminderNotifications.EXTRA_EPOCH))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                ReminderDiagnostics.record(appContext, "OCCURRENCE_ACTION_ERROR action=$action", error)
            } finally {
                pending.finish()
            }
        }
    }
}
