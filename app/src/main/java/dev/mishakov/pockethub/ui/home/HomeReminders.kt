package dev.mishakov.pockethub.ui.home

import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.mishakov.pockethub.data.*
import dev.mishakov.pockethub.model.OccurrenceState
import dev.mishakov.pockethub.model.ReminderDates
import dev.mishakov.pockethub.model.RepeatRule
import dev.mishakov.pockethub.notifications.ReminderOccurrenceController
import dev.mishakov.pockethub.ui.ReminderOccurrenceDialogs
import dev.mishakov.pockethub.ui.ReminderOccurrenceDetails
import dev.mishakov.pockethub.ui.ReminderSeriesActions
import dev.mishakov.pockethub.ui.ReminderTimeLine
import dev.mishakov.pockethub.ui.rememberReminderTime
import dev.mishakov.pockethub.ui.repeatLabel
import dev.mishakov.pockethub.ui.scheduleSummary
import dev.mishakov.pockethub.ui.theme.HubCard
import dev.mishakov.pockethub.ui.theme.HubIcon
import dev.mishakov.pockethub.ui.theme.LocalHubDark
import dev.mishakov.pockethub.ui.theme.OutlineIcon
import java.time.LocalDateTime
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

internal data class HomeSlot(
    val item: ReminderEntity,
    val slot: LocalDateTime,
    val time: LocalDateTime,
    val exception: ReminderOccurrenceEntity? = null
) {
    val slots get() = listOf(ReminderDates.formatStorage(slot))
    val expected get() = ReminderDates.formatStorage(time)
    fun isDue(now: ZonedDateTime) = time.toLocalDate() == now.toLocalDate() && !time.atZone(now.zone).isAfter(now)

    fun label(isToday: Boolean): String =
        time.format(DateTimeFormatter.ofPattern(if (isToday) "HH:mm" else "dd.MM.yyyy · HH:mm"))

}

internal fun HomeSlot.overdueColor(now: ZonedDateTime, dark: Boolean): Color? = when {
    !isDue(now) -> null
    dark -> Color(0xFFFF7580)
    else -> Color(0xFFB32737)
}

internal data class HomeAgenda(val today: List<HomeSlot>, val favorites: List<HomeSlot>)

internal fun homeAgenda(rows: List<ReminderEntity>, actions: List<ReminderOccurrenceEntity>, now: ZonedDateTime): HomeAgenda {
    val bySeries = actions.groupBy { it.seriesId }
    val today = mutableListOf<HomeSlot>()
    val favorites = mutableListOf<HomeSlot>()
    val order = compareBy<HomeSlot>({ it.time.atZone(now.zone).toInstant() }, { it.item.title }, { it.item.id }, { it.slot })
    for (item in rows) {
        if (!item.explicitlyActive) continue
        val exceptions = bySeries[item.id].orEmpty()
        val byId = exceptions.associateBy { it.id }
        val slots = item.remainingToday(now, exceptions, includeDelivered = true)
            .map { HomeSlot(item, it.originalSlot, it.effectiveLocal, byId[it.occurrenceId]) }.toMutableList()
        // Delivery alone is not completion. Keep the latest delivered slot
        // actionable until it is explicitly closed, moved or snoozed.
        val handled = item.openHandledToday(now, exceptions)
        if (handled != null && slots.none { it.slot == handled }) {
            slots += HomeSlot(item, handled, handled)
        }
        val allToday = item.remainingToday(now, exceptions, includeDelivered = true, allScheduledToday = true)
            .map { HomeSlot(item, it.originalSlot, it.effectiveLocal, byId[it.occurrenceId]) }.toMutableList()
        if (handled != null && allToday.none { it.slot == handled }) {
            allToday += HomeSlot(item, handled, handled)
        }
        today += allToday
        if (item.favorite) {
            val first = slots.minWithOrNull(order) ?: item.nextManageableTarget(now, exceptions)?.let {
                HomeSlot(item, it.slot, it.effectiveLocal, exceptions.firstOrNull { row -> row.originalDateTime() == it.slot })
            }
            if (first != null) favorites += first
        }
    }
    return HomeAgenda(today.sortedWith(order), favorites.sortedWith(order))
}

private data class HomeEntry(
    val item: ReminderEntity, val occurrence: HomeSlot? = null, val allScheduledToday: Boolean = false
)

@Composable
internal fun HomeReminders(
    rows: List<ReminderEntity>,
    controller: ReminderOccurrenceController,
    revision: Int,
    series: ReminderSeriesActions
) {
    val context = LocalContext.current
    val flow = remember(controller) { controller.observeCurrent() }
    val actions = flow.collectAsState(initial = null).value ?: return
    val now = rememberReminderTime(revision, rows, actions)
    val agenda = remember(rows, actions, now) { homeAgenda(rows, actions, now) }
    val prefs = remember(context) { context.getSharedPreferences("home_reminders", Context.MODE_PRIVATE) }
    var stars by rememberSaveable { mutableStateOf(prefs.getBoolean("stars", false)) }
    var expanded by rememberSaveable(stars) { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var menu by remember { mutableStateOf<HomeEntry?>(null) }
    fun open(entry: HomeEntry) {
        message = null
        menu = entry
    }
    menu?.let { entry ->
        HomeReminderMenu(entry, controller, series, now) { menu = null }
    }
    if (agenda.today.isEmpty() && rows.none { it.favorite }) return
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    fun runAction(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        message = null
        scope.launch {
            try { block() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { message = "Не удалось изменить срабатывание" }
            finally { busy = false }
        }
    }
    val visible = remember(agenda, stars, rows) {
        val slots = if (stars) agenda.favorites else agenda.today
        val entries = slots.map { HomeEntry(it.item, it, allScheduledToday = !stars) }
        if (!stars) entries else {
            // A disabled or completed favorite can still be edited, but never invent a slot for it.
            val scheduled = slots.mapTo(hashSetOf()) { it.item.id }
            entries + rows.filter { it.favorite && it.id !in scheduled }.sortedBy { it.title }.map { HomeEntry(it) }
        }
    }
    val enabled = !busy && menu == null
    HubCard(Modifier.fillMaxWidth().testTag("home-reminders")) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("Сегодня", "Избранные").forEachIndexed { index, label ->
                    FilterChip(selected = stars == (index == 1), onClick = {
                        stars = index == 1
                        prefs.edit().putBoolean("stars", stars).apply()
                        message = null
                    }, label = { Text(label) }, modifier = Modifier.testTag("home-tab-$index"))
                }
            }
            if (visible.isEmpty()) Text(if (stars) "Отметьте напоминание звёздочкой в списке" else "На сегодня всё",
                style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(vertical = 8.dp))
            visible.take(if (expanded) visible.size else 3).forEach { entry ->
                val row = entry.occurrence
                val isToday = row?.time?.toLocalDate() == now.toLocalDate()
                val subtitle = when {
                    row != null -> row.label(isToday)
                    !entry.item.explicitlyActive -> "Выключено"
                    else -> "Нет предстоящих срабатываний"
                }
                Row(Modifier.fillMaxWidth().heightIn(min = 52.dp), verticalAlignment = Alignment.CenterVertically) {
                    HomeActionLabel(
                        entry.item, subtitle, "home-actions-${entry.item.id}-${row?.slot ?: "series"}",
                        enabled, highlighted = row != null,
                        overdueColor = row?.overdueColor(now, LocalHubDark.current)
                    ) { open(entry) }
                    if (row != null && isToday) {
                        IconButton(enabled = enabled, onClick = { runAction {
                            message = controller.complete(row.item.id, row.slots, row.expected).message
                        } }, modifier = Modifier.testTag("home-done-${row.item.id}-${row.slot}")) {
                            OutlineIcon(HubIcon.CHECK, "Выполнить: ${row.item.title}", color = MaterialTheme.colorScheme.primary)
                        }
                    }
                }
            }
            if (visible.size > 3) TextButton(onClick = { expanded = !expanded }) {
                Text(if (expanded) "Свернуть" else "Показать все (${visible.size})")
            }
            message?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        }
    }
}

@Composable
private fun RowScope.HomeActionLabel(
    item: ReminderEntity, subtitle: String, tag: String, enabled: Boolean, highlighted: Boolean,
    overdueColor: Color? = null, onClick: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.weight(1f).testTag(tag)
            .clickable(enabled = enabled, role = Role.Button, onClickLabel = "Действия с напоминанием", onClick = onClick)
            .heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(item.title, maxLines = 2, overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.titleSmall, color = Color.Unspecified)
            ReminderTimeLine(subtitle, item.repeatLabel(),
                if (highlighted) colors.primary else colors.onSurfaceVariant,
                onHome = true, timeColor = overdueColor)
        }
        OutlineIcon(HubIcon.CHEVRON, size = 18.dp, color = colors.onSurfaceVariant)
    }
}

@Composable
private fun HomeReminderMenu(
    entry: HomeEntry,
    controller: ReminderOccurrenceController,
    series: ReminderSeriesActions,
    now: ZonedDateTime,
    onDismiss: () -> Unit
) {
    val item = entry.item
    val row = entry.occurrence
    val repeating = RepeatRule.fromKey(item.repeat) != RepeatRule.ONCE
    val seriesActions: @Composable () -> Unit = {
        TextButton(
            modifier = Modifier.fillMaxWidth().testTag("home-edit"),
            onClick = { onDismiss(); series.edit(item.id) }
        ) { Text(if (repeating) "Изменить серию" else "Изменить напоминание") }
        TextButton(
            modifier = Modifier.fillMaxWidth().testTag("home-delete"),
            onClick = { onDismiss(); series.requestDelete(item) }
        ) { Text(if (repeating) "Удалить серию" else "Удалить напоминание", color = MaterialTheme.colorScheme.error) }
    }
    if (row == null) {
        AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text("Напоминание") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text(item.title, style = MaterialTheme.typography.titleSmall)
                    Text(item.scheduleSummary(), style = MaterialTheme.typography.bodyMedium)
                    seriesActions()
                }
            },
            confirmButton = { TextButton(onClick = onDismiss) { Text("Закрыть") } }
        )
        return
    }

    // Keep the exact original slot even for moved occurrences and for the second
    // or later row of the same hourly series. Never look up the "next" slot here.
    ReminderOccurrenceDialogs(
        controller = controller,
        listTarget = OccurrenceTarget(item.id, row.slots, row.expected, item.title),
        scheduleSummary = item.scheduleSummary(),
        notificationRequest = null,
        allScheduledToday = entry.allScheduledToday,
        intervals = if (row.isDue(now)) SnoozeIntervalStore.get(LocalContext.current).intervals() else emptyList(),
        seriesActions = seriesActions,
        details = ReminderOccurrenceDetails(
            type = item.scheduleSummary(), original = row.slot, current = row.time,
            lastChange = when (row.exception?.stateValue()) {
                OccurrenceState.SNOOZED -> "Отложено"
                OccurrenceState.MOVED -> "Перенесено"
                else -> null
            }
        ),
        onFinished = onDismiss
    )
}
