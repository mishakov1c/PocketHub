package dev.mishakov.pockethub.notifications

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import dev.mishakov.pockethub.data.ReminderDao
import dev.mishakov.pockethub.model.ReminderDates
import dev.mishakov.pockethub.model.ReminderRecurrence
import dev.mishakov.pockethub.model.RepeatRule
import java.time.LocalDateTime
import java.time.ZoneId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * One alarm for the earliest pending occurrence, rather than one OS alarm per row.
 * After delivery, update, reboot or time change, reconcile Room and re-arm it.
 * All calculations use the unmodified original dueLocal anchor.
 */
class ReminderScheduler(
    private val context: Context,
    private val dao: ReminderDao
) {
    companion object {
        const val ACTION_ALARM = "dev.mishakov.pockethub.action.REMINDER_ALARM"
        private val lock = Mutex()
    }

    private val manager: AlarmManager = context.getSystemService(AlarmManager::class.java)

    fun canScheduleExactly(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S || manager.canScheduleExactAlarms()

    fun canNotify(): Boolean = ReminderNotifications.isAllowed(context)

    suspend fun reconcile() = withContext(Dispatchers.IO) {
        lock.withLock {
            ReminderNotifications.createChannel(context)
            val now = LocalDateTime.now()
            val canPost = canNotify()

            for (item in dao.getActive()) {
                val anchor = ReminderDates.parseStorage(item.dueLocal) ?: continue
                val rule = RepeatRule.fromKey(item.repeat)
                val latest = ReminderRecurrence.around(anchor, rule, item.hourInterval, now).latestDue

                // A series of missed repeats produces one alert for the most recent
                // occurrence, not one notification for every missed interval.
                if (canPost && latest != null &&
                    ReminderRecurrence.isUnseen(item.lastHandledLocal, latest)
                ) {
                    val slot = ReminderDates.formatStorage(latest)
                    try {
                        // Post first: a failed NotificationManager call must not consume the slot.
                        ReminderNotifications.show(context, item, latest)
                        dao.markHandled(item.id, item.dueLocal, slot)
                    } catch (error: SecurityException) {
                        Log.w("PocketHubReminder", "Notification permission changed", error)
                    } catch (error: RuntimeException) {
                        Log.e("PocketHubReminder", "Cannot deliver reminder", error)
                    }
                }
            }

            // Query again: once-only reminders may have become inactive above.
            val next = dao.getActive().mapNotNull { item ->
                val anchor = ReminderDates.parseStorage(item.dueLocal) ?: return@mapNotNull null
                ReminderRecurrence.around(
                    anchor,
                    RepeatRule.fromKey(item.repeat),
                    item.hourInterval,
                    LocalDateTime.now()
                ).nextDue
            }.minOrNull()
            scheduleNext(next)
        }
    }

    private fun scheduleNext(next: LocalDateTime?) {
        val pending = PendingIntent.getBroadcast(
            context,
            1,
            Intent(context, ReminderAlarmReceiver::class.java).setAction(ACTION_ALARM),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        manager.cancel(pending)
        if (next == null) return

        val timeMillis = next.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
            .coerceAtLeast(System.currentTimeMillis() + 1000L)

        if (canScheduleExactly()) {
            try {
                manager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, timeMillis, pending)
                return
            } catch (error: SecurityException) {
                Log.w("PocketHubReminder", "Exact alarm access revoked, using inexact fallback", error)
            }
        }
        manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, timeMillis, pending)
    }
}
