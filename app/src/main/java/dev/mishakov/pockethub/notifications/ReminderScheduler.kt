package dev.mishakov.pockethub.notifications

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import dev.mishakov.pockethub.MainActivity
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

    suspend fun reconcile(source: String = "unspecified") {
        ReminderDiagnostics.record(context, "RECONCILE_REQUEST source=$source")
        withContext(Dispatchers.IO) {
            ReminderDiagnostics.record(context, "RECONCILE_IO_START source=$source")
            try {
                ReminderRepository.mutationLock.withLock {
                    ReminderDiagnostics.recordState(context, "RECONCILE_LOCKED source=$source")
                    // Keep a retry armed if reading/writing Room or this coroutine fails.
                    // In particular, a failed one-time delivery has no "next" recurrence.
                    var next: Instant? = clock.instant().plusSeconds(60)
                    try {
                        ReminderNotifications.createChannel(context)
                        val now = clock.instant().atZone(ZoneId.systemDefault())
                        val canPost = canNotify()

                        val active = dao.getActive()
                        ReminderDiagnostics.record(context, "ACTIVE_ROWS count=${active.size}")
                        for (item in active) {
                            val anchor = ReminderDates.parseStorage(item.dueLocal) ?: continue
                            val rule = RepeatRule.fromKey(item.repeat)
                            val latest = ReminderRecurrence.around(anchor, rule, item.hourInterval, now).latestDue
                            ReminderDiagnostics.record(
                                context,
                                "ROW id=${item.id} rule=${item.repeat} anchor=${item.dueLocal} " +
                                    "hours=${item.hourInterval} handled=${item.lastHandledLocal} latest=$latest canPost=$canPost"
                            )

                            // A series of missed repeats produces one alert for the most recent
                            // occurrence, not one notification for every missed interval.
                            if (canPost && latest != null &&
                                ReminderRecurrence.isUnseen(item.lastHandledLocal, latest)
                            ) {
                                val slot = ReminderDates.formatStorage(latest)
                                try {
                                    // Post first: a failed NotificationManager call must not consume the slot.
                                    ReminderDiagnostics.record(context, "DELIVERY_CALL id=${item.id} slot=$slot source=$source")
                                    deliver(item, latest)
                                    ReminderDiagnostics.record(context, "DELIVERY_RETURNED id=${item.id} slot=$slot")
                                    val changed = dao.markHandled(item.id, item.dueLocal, slot)
                                    ReminderDiagnostics.record(context, "DB_HANDLED id=${item.id} slot=$slot changed=$changed")
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (error: SecurityException) {
                                    ReminderDiagnostics.record(context, "DELIVERY_PERMISSION_ERROR id=${item.id}", error)
                                    Log.w("PocketHubReminder", "Notification permission changed", error)
                                } catch (error: RuntimeException) {
                                    ReminderDiagnostics.record(context, "DELIVERY_ERROR id=${item.id}", error)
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
            } catch (cancelled: CancellationException) {
                ReminderDiagnostics.record(context, "RECONCILE_CANCELLED source=$source", cancelled)
                throw cancelled
            } catch (error: Exception) {
                ReminderDiagnostics.record(context, "RECONCILE_ERROR source=$source", error)
                throw error
            } finally {
                ReminderDiagnostics.record(context, "RECONCILE_END source=$source")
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
        ReminderDiagnostics.record(context, "ALARM_CANCEL next=$next")
        if (next == null) return

        val timeMillis = next.toEpochMilli().coerceAtLeast(clock.millis() + 1000L)

        val mechanism = ReminderDeliveryMechanism.current(context)
        val exact = canScheduleExactly()
        ReminderDiagnostics.record(
            context,
            "ALARM_SET_REQUEST mechanism=${mechanism.key} epochMs=$timeMillis " +
                "local=${Instant.ofEpochMilli(timeMillis).atZone(ZoneId.systemDefault())} " +
                "exact=$exact type=RTC_WAKEUP action=$ACTION_ALARM"
        )
        if (exact) {
            try {
                if (mechanism == ReminderDeliveryMechanism.ALARM_CLOCK) {
                    // The show intent opens PocketHub from the system "next alarm"
                    // indicator and keeps the alarm visible on the lock screen.
                    val showIntent = PendingIntent.getActivity(
                        context,
                        2,
                        Intent(context, MainActivity::class.java),
                        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                    )
                    manager.setAlarmClock(AlarmManager.AlarmClockInfo(timeMillis, showIntent), pending)
                    ReminderDiagnostics.record(context, "ALARM_SET mode=alarmClock epochMs=$timeMillis")
                    return
                }
                manager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, timeMillis, pending)
                ReminderDiagnostics.record(context, "ALARM_SET mode=exact epochMs=$timeMillis")
                return
            } catch (error: SecurityException) {
                ReminderDiagnostics.record(context, "ALARM_EXACT_REVOKED", error)
                Log.w("PocketHubReminder", "Exact alarm access revoked, using inexact fallback", error)
            }
        }
        manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, timeMillis, pending)
        ReminderDiagnostics.record(context, "ALARM_SET mode=inexact epochMs=$timeMillis")
    }
}
