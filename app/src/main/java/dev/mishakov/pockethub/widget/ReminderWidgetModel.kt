package dev.mishakov.pockethub.widget

import dev.mishakov.pockethub.data.ReminderEntity
import dev.mishakov.pockethub.data.ReminderOccurrenceEntity
import dev.mishakov.pockethub.data.nextScheduledUnseen
import dev.mishakov.pockethub.data.occurrenceIssue
import dev.mishakov.pockethub.data.scheduleIssue
import dev.mishakov.pockethub.ui.home.HomeSlot
import dev.mishakov.pockethub.ui.home.homeAgenda
import java.security.MessageDigest
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import kotlin.math.ceil

internal data class WidgetRow(
    val id: String,
    val title: String,
    val timeLabel: String,
    val slot: String,
    val effective: String,
    val canComplete: Boolean,
    val fingerprint: String
)

internal fun widgetCapacity(heightDp: Int, fontScale: Float): Int {
    val row = maxOf(48, ceil(40 * fontScale.toDouble()).toInt())
    val header = maxOf(36, ceil(24 * fontScale.toDouble()).toInt())
    return ((heightDp - header - 8) / row).coerceIn(1, 3)
}

/** The first actionable Home slot per series. Later dates are read-only previews. */
internal fun widgetRows(
    reminders: List<ReminderEntity>,
    actions: List<ReminderOccurrenceEntity>,
    now: ZonedDateTime
): List<WidgetRow> {
    val active = reminders.filter { it.explicitlyActive && it.id.isNotBlank() && it.scheduleIssue() == null }
    val bySeries = actions.groupBy { it.seriesId }
    val today = homeAgenda(active, actions, now).today.distinctBy { it.item.id }.associateBy { it.item.id }
    val order = compareBy<HomeSlot>({ it.time.atZone(now.zone).toInstant() }, { it.item.title }, { it.item.id }, { it.slot })
    return active.mapNotNull { item ->
        today[item.id]?.let { return@mapNotNull it }
        if (!item.active) return@mapNotNull null
        val exceptions = bySeries[item.id].orEmpty()
        val future = mutableListOf<HomeSlot>()
        item.nextScheduledUnseen(now, exceptions)?.let { future += HomeSlot(item, it, it) }
        for (row in exceptions) {
            if (row.stateValue()?.isDeliverable != true || row.deliveredLocal != null || row.occurrenceIssue() != null) continue
            val original = row.originalDateTime() ?: continue
            val effective = row.effectiveDateTime() ?: continue
            future += HomeSlot(item, original, effective)
        }
        future.filter { it.time.toLocalDate() > now.toLocalDate() }.minWithOrNull(order)
    }.sortedWith(order).take(3).map { target ->
        val item = target.item
        val action = bySeries[item.id]?.firstOrNull { it.originalDateTime() == target.slot }
        val sameDay = target.time.toLocalDate() == now.toLocalDate()
        val pattern = if (sameDay) "HH:mm" else "dd.MM · HH:mm"
        WidgetRow(
            item.id, item.title, target.time.format(DateTimeFormatter.ofPattern(pattern)),
            target.slots.single(), target.expected, sameDay && action?.occurrenceIssue() == null,
            fingerprint(target, action)
        )
    }
}

// Use an opaque PendingIntent identity, not a title or a cloud identifier. Delivery
// and favourite changes alone do not invalidate the user's explicit Done action.
private fun fingerprint(target: HomeSlot, action: ReminderOccurrenceEntity?): String {
    val item = target.item
    val values = listOf(
        item.id, item.title, item.dueLocal, item.repeat, item.repeatDay, item.repeatMonth,
        item.hourInterval, item.repeatWeekdays, item.quietStartHour, item.quietEndHour, item.syncLocalOnly,
        target.slot, target.time, action?.state, action?.changedLocal, action?.baseCounter, action?.baseDevice
    )
    val encoded = values.joinToString("") { value ->
        if (value == null) "-1:" else value.toString().let { it.length.toString() + ":" + it }
    }
    return MessageDigest.getInstance("SHA-256").digest(encoded.toByteArray()).joinToString("") {
        (it.toInt() and 255).toString(16).padStart(2, '0')
    }
}
