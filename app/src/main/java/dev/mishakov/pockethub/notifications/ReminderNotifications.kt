package dev.mishakov.pockethub.notifications

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import dev.mishakov.pockethub.MainActivity
import dev.mishakov.pockethub.data.*
import dev.mishakov.pockethub.model.ReminderDates
import dev.mishakov.pockethub.model.OccurrenceState
import java.time.LocalDateTime
import java.util.Locale

object ReminderNotifications {
    internal const val CHANNEL_ID = "pockethub_reminders_v1"
    private const val CONTENT_ROUTE_VERSION = 3
    private const val EXTRA_CONTENT_ROUTE = "dev.mishakov.pockethub.CONTENT_ROUTE"
    private const val EXTRA_OCCURRENCE = "dev.mishakov.pockethub.OCCURRENCE"
    const val EXTRA_EPOCH = "dev.mishakov.pockethub.SCHEDULE_EPOCH"
    const val EXTRA_SERIES_ID = "dev.mishakov.pockethub.SERIES_ID"
    const val EXTRA_OCCURRENCE_SLOTS = "dev.mishakov.pockethub.OCCURRENCE_SLOTS"
    const val EXTRA_EFFECTIVE_SLOT = "dev.mishakov.pockethub.EFFECTIVE_SLOT"
    const val ACTION_OPEN = "dev.mishakov.pockethub.action.OPEN_OCCURRENCE"
    const val ACTION_SNOOZE = "dev.mishakov.pockethub.action.SNOOZE_OCCURRENCE"
    const val ACTION_MOVE = "dev.mishakov.pockethub.action.MOVE_OCCURRENCE"
    const val ACTION_SKIP = "dev.mishakov.pockethub.action.SKIP_OCCURRENCE"
    const val ACTION_SKIP_DAY = "dev.mishakov.pockethub.action.SKIP_OCCURRENCE_DAY"

    fun isAllowed(context: Context): Boolean {
        val manager = context.getSystemService(NotificationManager::class.java)
        if (!manager.areNotificationsEnabled()) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return false
        return manager.getNotificationChannel(CHANNEL_ID)?.importance != NotificationManager.IMPORTANCE_NONE
    }

    fun createChannel(context: Context) {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Напоминания",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Уведомления по расписанию напоминаний"
            enableVibration(true)
        }
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    fun tag(seriesId: String): String = "reminder:" + seriesId

    fun show(context: Context, item: ReminderEntity, delivery: ReminderDelivery, refreshId: Int? = null) {
        if (!item.isScheduled) return
        if (!isAllowed(context)) {
            ReminderDiagnostics.record(context, "NOTIFY_BLOCKED id=${item.id}")
            throw SecurityException("Reminder notifications are disabled")
        }
        val manager = context.getSystemService(NotificationManager::class.java)
        val tag = tag(item.id)
        val slot = ReminderDates.formatStorage(delivery.effectiveLocal)
        val originalSlots = delivery.originalSlots.map(ReminderDates::formatStorage).distinct()
        // A successful post followed by a failed SQLite write must not alert
        // again while this very occurrence is still in the notification tray.
        if (refreshId == null && manager.activeNotifications.any {
                it.tag == tag &&
                    it.notification.extras.getString(EXTRA_EFFECTIVE_SLOT) == slot &&
                    it.notification.extras.getString(EXTRA_EPOCH) == item.scheduleEpoch &&
                    it.notification.extras.getStringArrayList(EXTRA_OCCURRENCE_SLOTS) == originalSlots
            }
        ) {
            DeliveryJournal.record(context, DeliverySource.delivery(delivery.source), DeliveryStep.VISIBLE)
            ReminderDiagnostics.record(context, "NOTIFY_ALREADY_VISIBLE id=${item.id} slot=$slot")
            return
        }
        // Keep the legacy series tag. Each simultaneous effective minute owns a separate
        // notification; rebuilding a reduced coincidence group updates its original ID.
        val visible = manager.activeNotifications.filter { it.tag == tag }
        // Do not resurrect a notification dismissed while reconciliation was
        // reading Room. Reuse its ID and timestamp only while still present.
        val refreshed = refreshId?.let { requested -> visible.firstOrNull { it.id == requested } ?: return }
        val notificationId = refreshId ?: visible.firstOrNull {
            it.notification.extras.getString(EXTRA_EFFECTIVE_SLOT) == slot
        }?.id ?: if (visible.none { it.id == 0 }) 0 else
            generateSequence(1) { it + 1 }.first { candidate -> visible.none { it.id == candidate } }
        // The notification already identifies a concrete effective delivery
        // and every original slot in its coincidence group. Body taps must
        // open that same occurrence control, never the base-series editor.
        val pending = occurrenceIntent(context, item.id, originalSlots, slot, ACTION_OPEN, item.scheduleEpoch)
        val actions = mutableListOf<Notification.Action>()
        if (delivery.snoozeIntervals.isNotEmpty()) {
            actions += Notification.Action.Builder(
                android.R.drawable.ic_menu_recent_history,
                "Отложить",
                occurrenceIntent(context, item.id, originalSlots, slot, ACTION_SNOOZE, item.scheduleEpoch)
            ).build()
        }
        actions += Notification.Action.Builder(
            android.R.drawable.ic_menu_agenda,
            "Перенести",
            occurrenceIntent(context, item.id, originalSlots, slot, ACTION_MOVE, item.scheduleEpoch)
        ).build()
        actions += Notification.Action.Builder(
            android.R.drawable.ic_menu_close_clear_cancel,
            "Пропустить",
            if (originalSlots.size > 1 || delivery.skipHasChoice) {
                occurrenceIntent(context, item.id, originalSlots, slot, ACTION_SKIP, item.scheduleEpoch)
            } else {
                skipIntent(context, item.id, originalSlots, slot, item.scheduleEpoch)
            }
        ).build()
        val text = contentText(delivery)
        val builder = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_popup_reminder)
            .setContentTitle(item.title)
            .setContentText(text)
            .setContentIntent(pending)
            // Opening a coincidence must not consume the shared signal:
            // the selected action will reconcile its remaining exact slots.
            .setAutoCancel(originalSlots.size == 1)
            .setOnlyAlertOnce(refreshId != null)
            .setCategory(Notification.CATEGORY_REMINDER)
            .addExtras(Bundle().apply {
                putInt(EXTRA_CONTENT_ROUTE, CONTENT_ROUTE_VERSION)
                putString(EXTRA_OCCURRENCE, slot)
                putString(EXTRA_EFFECTIVE_SLOT, slot)
                putString(EXTRA_SERIES_ID, item.id)
                putString(EXTRA_EPOCH, item.scheduleEpoch)
                putStringArrayList(EXTRA_OCCURRENCE_SLOTS, ArrayList(originalSlots))
            })
            .setWhen(refreshed?.notification?.`when` ?: System.currentTimeMillis())
            .setShowWhen(true)
        actions.forEach { builder.addAction(it) }
        val notification = builder.build()
        ReminderDiagnostics.record(context, "NOTIFY_REQUEST id=${item.id} slot=$slot channel=$CHANNEL_ID")
        manager.notify(tag, notificationId, notification)
        if (refreshId != null) return
        DeliveryJournal.record(context, DeliverySource.delivery(delivery.source), DeliveryStep.POST,
            delivery.effectiveLocal.atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli())
        ReminderDiagnostics.record(context, "NOTIFY_RETURNED id=${item.id} slot=$slot")
    }

    fun show(context: Context, item: ReminderEntity, occurrence: LocalDateTime) {
        show(
            context,
            item,
            ReminderDelivery(
                effectiveLocal = occurrence,
                originalSlots = listOf(occurrence),
                plannedSlot = occurrence,
                exceptionIds = emptyList(),
                skipHasChoice = false,
                snoozeIntervals = emptyList()
            )
        )
    }

    private fun contentText(delivery: ReminderDelivery): String {
        fun format(slot: LocalDateTime) = ReminderDates.formatDisplay(ReminderDates.formatStorage(slot))
        if (delivery.originalSlots.size > 1)
            return "Совпадение срабатываний (${delivery.originalSlots.size}): " + format(delivery.effectiveLocal)
        val original = delivery.originalSlots.singleOrNull()
        val label = when (original?.let(delivery.slotOrigins::get)) {
            OccurrenceState.MOVED -> "Перенесено с"
            OccurrenceState.SNOOZED -> "Отложено с"
            else -> null
        }
        return when {
            label != null && original != null -> {
                val effective = delivery.effectiveLocal
                val pattern = when {
                    original.toLocalDate() == effective.toLocalDate() -> "HH:mm"
                    original.year == effective.year -> "dd.MM HH:mm"
                    else -> "dd.MM.yy HH:mm"
                }
                val formatter = java.time.format.DateTimeFormatter.ofPattern(pattern)
                "$label ${original.format(formatter)} · ${effective.format(formatter)}"
            }
            original != null && original != delivery.effectiveLocal -> format(delivery.effectiveLocal)
            else -> "По расписанию: " + format(delivery.effectiveLocal)
        }
    }

    /** Called under the scheduler lock after local writes and incoming merges. */
    internal suspend fun reconcileVisible(
        context: Context, dao: ReminderDao, actions: ReminderOccurrenceDao, now: java.time.ZonedDateTime
    ) {
        val manager = context.getSystemService(NotificationManager::class.java)
        for (visible in manager.activeNotifications) {
            val extras = visible.notification.extras
            val id = extras.getString(EXTRA_SERIES_ID) ?: continue
            if (visible.tag != tag(id)) continue
            val item = dao.getById(id)
            if (item == null || !item.isScheduled || !item.explicitlyActive || extras.getString(EXTRA_EPOCH) != item.scheduleEpoch) {
                manager.cancel(visible.tag, visible.id)
                continue
            }
            val effective = extras.getString(EXTRA_EFFECTIVE_SLOT)?.let(ReminderDates::parseStorage) ?: continue
            val slots = extras.getStringArrayList(EXTRA_OCCURRENCE_SLOTS)?.mapNotNull(ReminderDates::parseStorage) ?: continue
            val rows = actions.getForSeries(id).filter { it.scheduleEpoch == item.scheduleEpoch }
            val remaining = slots.filter { slot ->
                val row = rows.firstOrNull { it.originalDateTime() == slot }
                if (row == null) slot == effective && item.isScheduledSlot(slot)
                else row.stateValue()?.isDeliverable == true && row.effectiveDateTime() == effective
            }
            if (remaining.isEmpty()) manager.cancel(visible.tag, visible.id)
            else {
                val origins = rows.mapNotNull { row ->
                    val original = row.originalDateTime()
                    val state = row.stateValue()
                    if (original != null && original in remaining && state?.isDeliverable == true)
                        original to state else null
                }.toMap()
                val delivery = ReminderDelivery(effective, remaining, null, emptyList(), false, slotOrigins = origins)
                if (remaining != slots || extras.getInt(EXTRA_CONTENT_ROUTE) != CONTENT_ROUTE_VERSION ||
                    extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() != item.title ||
                    extras.getCharSequence(Notification.EXTRA_TEXT)?.toString() != contentText(delivery)) {
                    val choice = item.remainingFrom(now, rows, effective).any { it.originalSlot !in remaining }
                    val intervals = item.allowedSnoozeMinutes(now, rows, remaining.toSet(), SnoozeIntervalStore.get(context).intervals())
                    show(context, item, delivery.copy(skipHasChoice = choice, snoozeIntervals = intervals), refreshId = visible.id)
                }
            }
        }
    }

    /** Explicit disable or deletion cancels every visible delivery of the series. */
    fun cancelSeries(context: Context, seriesId: String) {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.activeNotifications.filter { it.tag == tag(seriesId) }.forEach { manager.cancel(it.tag, it.id) }
    }

    /** Used when a series tombstone arrives: no visible reminder may survive it. */
    fun cancelAll(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.activeNotifications
            .filter { it.tag?.startsWith("reminder:") == true }
            .forEach { manager.cancel(it.tag, it.id) }
    }

    private fun occurrenceIntent(
        context: Context,
        seriesId: String,
        slots: List<String>,
        effective: String,
        action: String, epoch: String?
    ): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            data = occurrenceUri(seriesId, action, slots, effective, epoch)
            putExtra(MainActivity.EXTRA_OPEN_REMINDERS, true)
            putExtra(MainActivity.EXTRA_REMINDER_ACTION, action)
            putExtra(MainActivity.EXTRA_REMINDER_SERIES_ID, seriesId)
            putStringArrayListExtra(MainActivity.EXTRA_REMINDER_SLOTS, ArrayList(slots))
            putExtra(MainActivity.EXTRA_REMINDER_EFFECTIVE, effective)
            putExtra(EXTRA_EPOCH, epoch)
        }
        return PendingIntent.getActivity(
            context,
            requestCode(seriesId, action, effective + epoch.orEmpty()),
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    private fun skipIntent(
        context: Context,
        seriesId: String,
        slots: List<String>,
        effective: String, epoch: String?
    ): PendingIntent {
        val intent = Intent(context, ReminderActionReceiver::class.java).apply {
            action = ACTION_SKIP
            data = occurrenceUri(seriesId, ACTION_SKIP, slots, effective, epoch)
            putExtra(EXTRA_SERIES_ID, seriesId)
            putStringArrayListExtra(EXTRA_OCCURRENCE_SLOTS, ArrayList(slots))
            putExtra(EXTRA_EFFECTIVE_SLOT, effective)
            putExtra(EXTRA_EPOCH, epoch)
        }
        return PendingIntent.getBroadcast(
            context,
            requestCode(seriesId, ACTION_SKIP, effective + epoch.orEmpty()),
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    // PendingIntent equality ignores extras. A URI with the complete
    // immutable target prevents request-code collisions or a stale group
    // from reusing another slot after a notification update.
    private fun occurrenceUri(seriesId: String, action: String, slots: List<String>, effective: String, epoch: String?) =
        android.net.Uri.Builder().scheme("pockethub-reminder").authority("notification")
            .appendPath(action).appendPath(seriesId).appendPath(epoch ?: "legacy")
            .appendPath(effective).apply { slots.forEach { appendPath(it) } }.build()

    private fun requestCode(seriesId: String, action: String, effective: String): Int =
        String.format(Locale.ROOT, "%s|%s|%s", seriesId, action, effective).hashCode()
}
