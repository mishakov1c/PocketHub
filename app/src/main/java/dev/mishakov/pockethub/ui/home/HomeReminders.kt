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
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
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
import dev.mishakov.pockethub.ui.AgendaCommand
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
    fun isDue(now: ZonedDateTime) = !time.atZone(now.zone).isAfter(now)

    fun target() = OccurrenceTarget(item.id, slots, expected, item.title, item, exception)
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
    val order = compareBy<HomeSlot>({ it.time }, { it.item.id }, { it.slot })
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
        today += item.openForDay(now, exceptions)
            .map { HomeSlot(item, it.originalSlot, it.effectiveLocal, byId[it.occurrenceId]) }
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
    val item: ReminderEntity, val occurrence: HomeSlot? = null
)

@Composable
internal fun HomeReminders(
    rows: List<ReminderEntity>,
    controller: ReminderOccurrenceController,
    revision: Int,
    series: ReminderSeriesActions
) {
    val context = LocalContext.current
    val day = rememberReminderTime(revision).toLocalDate()
    val flow = remember(controller, day) { controller.observeCurrent(day) }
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
        HomeReminderMenu(entry, controller, series, onSeriesChange = { action ->
            menu = null
            try { action() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (blocked: ReminderChangeBlocked) { message = blocked.reason }
            catch (_: Exception) { message = "Не удалось изменить напоминание" }
        }) { menu = null }
    }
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
        val entries = slots.map { HomeEntry(it.item, it) }
        if (!stars) entries else {
            // A disabled or completed favorite can still be edited, but never invent a slot for it.
            val scheduled = slots.mapTo(hashSetOf()) { it.item.id }
            entries + rows.filter { it.favorite && it.id !in scheduled }.sortedBy { it.title }.map { HomeEntry(it) }
        }
    }
    val enabled = !busy && menu == null
    var keyboardTarget by remember { mutableStateOf<Pair<String, LocalDateTime?>?>(null) }
    var keyboardIndex by remember { mutableIntStateOf(0) }
    val shown = if (stars && !expanded) visible.take(3) else visible
    val keys = shown.map { it.item.id to it.occurrence?.slot }
    val fallback = keyboardTarget?.takeIf { it !in keys }?.let { keys.getOrNull(minOf(keys.lastIndex, keyboardIndex)) }
    HubCard(Modifier.fillMaxWidth().testTag("home-reminders")) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("Сегодня · ${agenda.today.size}", "Избранные").forEachIndexed { index, label ->
                    FilterChip(selected = stars == (index == 1), onClick = {
                        stars = index == 1
                        prefs.edit().putBoolean("stars", stars).apply()
                        message = null
                        keyboardTarget = null
                    }, label = { Text(label) }, modifier = Modifier.testTag("home-tab-$index"))
                }
            }
            if (!stars) Text(now.format(DateTimeFormatter.ofPattern("EEEE, d MMMM", java.util.Locale.forLanguageTag("ru-RU"))),
                color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
            if (visible.isEmpty()) Text(if (stars) "Отметьте напоминание звёздочкой в списке" else "На сегодня дел нет",
                style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(vertical = 8.dp))
            val overdue = if (stars) 0 else agenda.today.count { it.isDue(now) }
            if (!stars && visible.isNotEmpty()) Text("Просроченные $overdue",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(vertical = 6.dp))
            shown.forEachIndexed { index, entry ->
                if (!stars && index == overdue) Text("Предстоящие ${visible.size - overdue}",
                    style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(vertical = 6.dp))
                val row = entry.occurrence
                val isToday = row?.time?.toLocalDate() == now.toLocalDate()
                val subtitle = when {
                    row != null -> row.label(isToday)
                    !entry.item.explicitlyActive -> "Выключено"
                    else -> "Нет предстоящих срабатываний"
                }
                key(entry.item.id, row?.slot) {
                    val focus = remember { FocusRequester() }
                    val identity = keys[index]
                    LaunchedEffect(fallback, enabled) {
                        if (enabled && fallback == identity) focus.requestFocus()
                    }
                    Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).onFocusChanged {
                        if (it.hasFocus) {
                            keyboardTarget = identity
                            keyboardIndex = index
                        }
                    }, verticalAlignment = Alignment.CenterVertically) {
                        HomeActionLabel(
                            entry.item, subtitle, "home-actions-${entry.item.id}-${row?.slot ?: "series"}",
                            enabled, highlighted = row != null, focus = focus,
                            origin = row?.takeIf { it.slot != it.time && it.exception != null }?.let {
                                val reason = if (it.exception?.stateValue() == OccurrenceState.MOVED) "Перенесено" else "Отложено"
                                val from = if (it.slot.toLocalDate() == it.time.toLocalDate())
                                    it.slot.format(DateTimeFormatter.ofPattern("HH:mm")) else ReminderDates.formatDisplay(it.slots.single())
                                "$reason с $from"
                            },
                            overdueColor = row?.overdueColor(now, LocalHubDark.current)
                        ) { open(entry) }
                        if (row != null && (!stars || isToday)) {
                            IconButton(enabled = enabled, onClick = { runAction {
                                val plan = controller.plan(row.target())
                                message = if (plan == null) "Срабатывание уже изменилось. Обновите список."
                                    else controller.complete(plan).message
                            } }, modifier = Modifier.testTag("home-done-${row.item.id}-${row.slot}")) {
                                OutlineIcon(HubIcon.CHECK, "Выполнить: ${row.item.title}", color = MaterialTheme.colorScheme.primary)
                            }
                        }
                        IconButton(enabled = enabled, onClick = { open(entry) },
                            modifier = Modifier.testTag("home-more-${entry.item.id}-${row?.slot}")) {
                            OutlineIcon(HubIcon.MORE_VERTICAL, "Действия с напоминанием ${entry.item.title}")
                        }
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                }
            }
            if (!stars && visible.isNotEmpty() && overdue == visible.size)
                Text("Предстоящие 0", style = MaterialTheme.typography.titleSmall)
            if (stars && visible.size > 3) TextButton(onClick = { expanded = !expanded }) {
                Text(if (expanded) "Свернуть" else "Показать все (${visible.size})")
            }
            message?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        }
    }
}

@Composable
private fun RowScope.HomeActionLabel(
    item: ReminderEntity, subtitle: String, tag: String, enabled: Boolean, highlighted: Boolean,
    focus: FocusRequester, origin: String? = null, overdueColor: Color? = null, onClick: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.weight(1f).testTag(tag).focusRequester(focus)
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
            if (origin != null) Text(origin, maxLines = 1, overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        }
    }
}

@Composable
private fun HomeReminderMenu(
    entry: HomeEntry,
    controller: ReminderOccurrenceController,
    series: ReminderSeriesActions,
    onSeriesChange: suspend (suspend () -> Unit) -> Unit,
    onDismiss: () -> Unit
) {
    val item = entry.item
    val row = entry.occurrence
    val repeating = RepeatRule.fromKey(item.repeat) != RepeatRule.ONCE
    val seriesActions: @Composable (OccurrencePlan?) -> Unit = { plan ->
        Text(if (repeating) "СЕРИЯ" else "НАПОМИНАНИЕ", style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(vertical = 8.dp))
        AgendaCommand(HubIcon.EDIT, "home-edit", if (repeating) "Изменить серию" else "Изменить напоминание") {
            onDismiss()
            series.edit(item.id)
        }
        AgendaCommand(HubIcon.STAR, "home-favorite",
            if (item.favorite) "Убрать из избранного" else "Добавить в избранное") {
            series.changeFromHome { onSeriesChange { series.favorite(item, plan) } }
        }
        if (item.explicitlyActive && row != null) AgendaCommand(HubIcon.PAUSE, "home-disable",
            if (repeating) "Выключить серию" else "Выключить напоминание") {
            series.changeFromHome { onSeriesChange { series.disable(item, plan) } }
        }
        HorizontalDivider()
        AgendaCommand(HubIcon.DELETE, "home-delete", if (repeating) "Удалить всю серию" else "Удалить напоминание") {
            onDismiss()
            series.requestDelete(item, plan)
        }
    }
    if (row == null) {
        AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text("Напоминание") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text(item.title, style = MaterialTheme.typography.titleSmall)
                    Text(item.scheduleSummary(), style = MaterialTheme.typography.bodyMedium)
                    seriesActions(null)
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
        listTarget = row.target(),
        scheduleSummary = item.scheduleSummary(),
        notificationRequest = null,
        intervals = SnoozeIntervalStore.get(LocalContext.current).intervals(),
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
