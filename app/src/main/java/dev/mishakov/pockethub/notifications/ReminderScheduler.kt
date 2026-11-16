package dev.mishakov.pockethub.notifications

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import dev.mishakov.pockethub.data.ReminderDao
import dev.mishakov.pockethub.data.ReminderEntity
import dev.mishakov.pockethub.data.ReminderRepository
import dev.mishakov.pockethub.model.ReminderDates
import dev.mishakov.pockethub.model.ReminderRecurrence
import dev.mishakov.pockethub.model.RepeatRule
import java.time.Clock
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * One alarm for the earliest pending occurrence, rather than one OS alarm per row.
 * After delivery, update, reboot or time change, reconcile Room and re-arm it.
 * All calculations use the unmodified original dueLocal anchor.
 */
class ReminderScheduler(
    private val context: Context,
    private val dao: ReminderDao,
    private val clock: Clock = Clock.systemUTC(),
    private val deliver: (ReminderEntity, LocalDateTime) -> Unit = { item, slot ->
        ReminderNotifications.show(context, item, slot)
    }
) {
    companion object {
        const val ACTION_ALARM = "dev.mishakov.pockethub.action.REMINDER_ALARM"
    }

    private val manager: AlarmManager = context.getSystemService(AlarmManager::class.java)

    fun canScheduleExactly(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S || manager.canScheduleExactAlarms()

    fun canNotify(): Boolean = ReminderNotifications.isAllowed(context)

    suspend fun reconcile() = withContext(Dispatchers.IO) {
        ReminderRepository.mutationLock.withLock {
            // Keep a retry armed if reading/writing Room or this coroutine fails.
            // In particular, a failed one-time delivery has no "next" recurrence.
            var next: Instant? = clock.instant().plusSeconds(60)
            try {
                ReminderNotifications.createChannel(context)
                val now = clock.instant().atZone(ZoneId.systemDefault())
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
                            deliver(item, latest)
                            dao.markHandled(item.id, item.dueLocal, slot)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: SecurityException) {
                            Log.w("PocketHubReminder", "Notification permission changed", error)
                        } catch (error: RuntimeException) {
                            Log.e("PocketHubReminder", "Cannot deliver reminder", error)
                        }
                    }
                }

                // Query again: once-only reminders may have become inactive above.
                val remaining = dao.getActive()
                val planningNow = clock.instant().atZone(ZoneId.systemDefault())
                next = remaining.mapNotNull { item ->
                    val anchor = ReminderDates.parseStorage(item.dueLocal) ?: return@mapNotNull null
                    val rule = RepeatRule.fromKey(item.repeat)
                    val range = ReminderRecurrence.around(anchor, rule, item.hourInterval, planningNow)
                    var upcoming = range.nextDue
                    val handled = item.lastHandledLocal?.let(ReminderDates::parseStorage)
                    // A clock rollback must not schedule an already handled local slot
                    // in the past (which would otherwise wake us every second).
                    if (upcoming != null && handled != null && !upcoming.isAfter(handled)) {
                        upcoming = ReminderRecurrence.around(anchor, rule, item.hourInterval, handled).nextDue
                    }
                    val future = upcoming?.atZone(planningNow.zone)?.toInstant()
                    if (canPost && range.latestDue?.let {
                            ReminderRecurrence.isUnseen(item.lastHandledLocal, it)
                        } == true
                    ) {
                        // Also covers an occurrence becoming due while the first pass
                        // was running. Do not silently advance to the next period.
                        val retry = planningNow.toInstant().plusSeconds(60)
                        if (future == null || retry.isBefore(future)) retry else future
                    } else future
                }.minOrNull()
            } finally {
                withContext(NonCancellable) { scheduleNext(next) }
            }
        }
    }

    private fun scheduleNext(next: Instant?) {
        val pending = PendingIntent.getBroadcast(
            context,
            1,
            Intent(context, ReminderAlarmReceiver::class.java).setAction(ACTION_ALARM),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        manager.cancel(pending)
        if (next == null) return

        val timeMillis = next.toEpochMilli().coerceAtLeast(clock.millis() + 1000L)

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
