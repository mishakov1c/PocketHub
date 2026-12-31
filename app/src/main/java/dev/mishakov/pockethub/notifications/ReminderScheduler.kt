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
import dev.mishakov.pockethub.data.ReminderOccurrenceDao
import dev.mishakov.pockethub.data.ReminderRepository
import dev.mishakov.pockethub.data.SnoozeIntervalStore
import dev.mishakov.pockethub.data.allowedSnoozeMinutes
import dev.mishakov.pockethub.data.deliveryGroups
import dev.mishakov.pockethub.data.latestUnseenScheduled
import dev.mishakov.pockethub.data.nextScheduledUnseen
import dev.mishakov.pockethub.model.ReminderDates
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
 * All calculations use the unmodified original dueLocal anchor; occurrence
 * exceptions only decide which concrete slots are delivered.
 */
class ReminderScheduler(
    private val context: Context,
    private val dao: ReminderDao,
    private val occurrenceDao: ReminderOccurrenceDao? = null,
    private val clock: Clock = Clock.systemUTC(),
    private val deliver: (ReminderEntity, ReminderDelivery) -> Unit = { item, delivery ->
        ReminderNotifications.show(context, item, delivery)
    }
) {
    /** Compatibility constructor for callers that only need the planned slot. */
    constructor(
        context: Context,
        dao: ReminderDao,
        clock: Clock,
        deliver: (ReminderEntity, LocalDateTime) -> Unit
    ) : this(context, dao, null, clock, { item, delivery -> deliver(item, delivery.effectiveLocal) })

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
                        if (occurrenceDao != null) ReminderNotifications.reconcileVisible(context, dao, occurrenceDao, now)

                        val active = dao.getActive()
                        val current = occurrenceDao?.currentSlots(now.toLocalDate().toString()).orEmpty()
                            .groupBy { it.seriesId }
                        ReminderDiagnostics.record(context, "ACTIVE_ROWS count=${active.size}")
                        for (item in active) {
                            val exceptions = current[item.id].orEmpty().filter { it.scheduleEpoch == item.scheduleEpoch }
                            val latest = item.latestUnseenScheduled(now, exceptions)
                            ReminderDiagnostics.record(
                                context,
                                "ROW id=${item.id} rule=${item.repeat} anchor=${item.dueLocal} " +
                                    "hours=${item.hourInterval} handled=${item.lastHandledLocal} " +
                                    "latest=$latest exceptions=${exceptions.size} canPost=$canPost"
                            )

                            // A series of missed repeats produces one alert for the most recent
                            // occurrence, not one notification for every missed interval. A moved
                            // or snoozed occurrence is delivered at its own effective time.
                            if (!canPost) continue
                            for (group in item.deliveryGroups(now, exceptions)) {
                                val slot = ReminderDates.formatStorage(group.effectiveLocal)
                                try {
                                    // Post first: a failed NotificationManager call must not consume
                                    // the occurrence.
                                    ReminderDiagnostics.record(
                                        context,
                                        "DELIVERY_CALL id=${item.id} slot=$slot source=$source " +
                                            "originals=${group.originalSlots.size} exceptions=${group.exceptionIds.size}"
                                    )
                                    deliver(
                                        item,
                                        ReminderDelivery(
                                            effectiveLocal = group.effectiveLocal,
                                            source = source,
                                            originalSlots = group.originalSlots,
                                            plannedSlot = group.plannedSlot,
                                            exceptionIds = group.exceptionIds,
                                            skipHasChoice = group.skipHasChoice,
                                            snoozeIntervals = item.allowedSnoozeMinutes(
                                                now,
                                                exceptions,
                                                group.originalSlots.toSet(),
                                                SnoozeIntervalStore.get(context).intervals()
                                            ),
                                            slotOrigins = exceptions.mapNotNull { row ->
                                                val original = row.originalDateTime()
                                                val state = row.stateValue()
                                                if (original != null && original in group.originalSlots &&
                                                    state?.isDeliverable == true) original to state else null
                                            }.toMap()
                                        )
                                    )
                                    ReminderDiagnostics.record(context, "DELIVERY_RETURNED id=${item.id} slot=$slot")
                                    if (group.plannedSlot != null) {
                                        val changed = dao.markHandled(item.id, requireNotNull(item.dueLocal), slot)
                                        ReminderDiagnostics.record(
                                            context, "DB_HANDLED id=${item.id} slot=$slot changed=$changed"
                                        )
                                    }
                                    for (occurrenceId in group.exceptionIds) {
                                        val changed = occurrenceDao?.markDelivered(occurrenceId, slot) ?: 0
                                        ReminderDiagnostics.record(
                                            context,
                                            "DB_OCCURRENCE_DELIVERED id=$occurrenceId slot=$slot changed=$changed"
                                        )
                                    }
                                    if (item.repeat == "once" && group.exceptionIds.isNotEmpty()) {
                                        group.originalSlots.firstOrNull()?.let { original ->
                                            dao.closeOnce(item.id, ReminderDates.formatStorage(original))
                                        }
                                    }
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (error: SecurityException) {
                                    DeliveryJournal.record(context, DeliverySource.delivery(source), DeliveryStep.BLOCKED)
                                    ReminderDiagnostics.record(context, "DELIVERY_PERMISSION_ERROR id=${item.id}", error)
                                    Log.w("PocketHubReminder", "Notification permission changed", error)
                                } catch (error: RuntimeException) {
                                    DeliveryJournal.record(context, DeliverySource.delivery(source), DeliveryStep.ERROR,
                                        stage = DeliveryStage.NOTIFICATION)
                                    ReminderDiagnostics.record(context, "DELIVERY_ERROR id=${item.id}", error)
                                    Log.e("PocketHubReminder", "Cannot deliver reminder", error)
                                }
                            }
                        }

                        // Query again: once-only reminders may have become inactive above.
                        val remainingRows = dao.getActive()
                        val planningNow = clock.instant().atZone(ZoneId.systemDefault())
                        val remaining = occurrenceDao?.currentSlots(planningNow.toLocalDate().toString()).orEmpty()
                            .groupBy { it.seriesId }
                        var blocked = false
                        next = remainingRows.mapNotNull { item ->
                            val exceptions = remaining[item.id].orEmpty().filter { it.scheduleEpoch == item.scheduleEpoch }
                            val pending = item.deliveryGroups(planningNow, exceptions).isNotEmpty()
                            if (!canPost && pending) blocked = true
                            val scheduled = item.nextScheduledUnseen(planningNow, exceptions)
                                ?.atZone(planningNow.zone)?.toInstant()
                            val moved = exceptions.asSequence()
                                .filter {
                                    it.stateValue()?.isDeliverable == true && it.deliveredLocal == null
                                }
                                .mapNotNull { it.effectiveDateTime() }
                                .map { it.atZone(planningNow.zone).toInstant() }
                                .filter { it.isAfter(planningNow.toInstant()) }
                                .minOrNull()
                            val future = listOfNotNull(scheduled, moved).minOrNull()
                            if (canPost && pending) {
                                // Also covers an occurrence becoming due while the first pass
                                // was running. Do not silently advance to the next period.
                                val retry = planningNow.toInstant().plusSeconds(60)
                                listOfNotNull(future, retry).minOrNull()
                            } else future
                        }.minOrNull()
                        if (blocked) DeliveryJournal.record(context, DeliverySource.delivery(source),
                            DeliveryStep.BLOCKED, stage = DeliveryStage.NOTIFICATION)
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
        val trace = DeliveryTrace.fresh()
        val pending = PendingIntent.getBroadcast(
            context,
            1,
            Intent(context, ReminderAlarmReceiver::class.java).setAction(ACTION_ALARM).putExtra(DeliveryTrace.EXTRA, trace),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        manager.cancel(pending)
        DeliveryJournal.record(context, DeliverySource.ALARM, DeliveryStep.DISARM)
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
                    DeliveryJournal.record(context, DeliverySource.ALARM, DeliveryStep.SET, timeMillis, trace = trace)
                    ReminderDiagnostics.record(context, "ALARM_SET mode=alarmClock epochMs=$timeMillis")
                    return
                }
                manager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, timeMillis, pending)
                DeliveryJournal.record(context, DeliverySource.ALARM, DeliveryStep.SET, timeMillis, trace = trace)
                ReminderDiagnostics.record(context, "ALARM_SET mode=exact epochMs=$timeMillis")
                return
            } catch (error: SecurityException) {
                ReminderDiagnostics.record(context, "ALARM_EXACT_REVOKED", error)
                Log.w("PocketHubReminder", "Exact alarm access revoked, using inexact fallback", error)
            }
        }
        manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, timeMillis, pending)
        DeliveryJournal.record(context, DeliverySource.ALARM, DeliveryStep.INEXACT, timeMillis, trace = trace)
        ReminderDiagnostics.record(context, "ALARM_SET mode=inexact epochMs=$timeMillis")
    }
}
