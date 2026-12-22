package dev.mishakov.pockethub.notifications

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dev.mishakov.pockethub.data.ReminderDatabase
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
        if (action != ReminderNotifications.ACTION_SKIP &&
            action != ReminderNotifications.ACTION_SKIP_DAY
        ) return
        val seriesId = intent.getStringExtra(ReminderNotifications.EXTRA_SERIES_ID).orEmpty()
        val slots = intent.getStringArrayListExtra(ReminderNotifications.EXTRA_OCCURRENCE_SLOTS)
            ?.filter { it.isNotBlank() }
            .orEmpty()
        if (seriesId.isBlank() || slots.isEmpty()) return
        val effective = intent.getStringExtra(ReminderNotifications.EXTRA_EFFECTIVE_SLOT)
        val pending = goAsync()
        val appContext = context.applicationContext
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                val database = ReminderDatabase.getInstance(appContext)
                val controller = ReminderOccurrenceController(appContext, database)
                when (action) {
                    ReminderNotifications.ACTION_SKIP ->
                        controller.skip(seriesId, slots, effective)
                    ReminderNotifications.ACTION_SKIP_DAY ->
                        controller.skipRemainingToday(seriesId, slots, effective)
                }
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
