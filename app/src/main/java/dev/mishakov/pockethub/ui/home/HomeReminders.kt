package dev.mishakov.pockethub.ui.home

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import dev.mishakov.pockethub.data.*
import dev.mishakov.pockethub.model.OccurrenceState
import dev.mishakov.pockethub.model.ReminderDates
import dev.mishakov.pockethub.model.RepeatRule
import dev.mishakov.pockethub.notifications.ReminderOccurrenceController
import dev.mishakov.pockethub.ui.ReminderActionRequest
import dev.mishakov.pockethub.ui.ReminderOccurrenceDialogs
import dev.mishakov.pockethub.ui.ReminderOccurrenceDetails
import dev.mishakov.pockethub.ui.ReminderOccurrenceDetailsContent
import dev.mishakov.pockethub.ui.ReminderSeriesActions
import dev.mishakov.pockethub.ui.ReminderTimeLine
import dev.mishakov.pockethub.ui.repeatLabel
import dev.mishakov.pockethub.ui.scheduleSummary
import dev.mishakov.pockethub.ui.theme.HubCard
import dev.mishakov.pockethub.ui.theme.HubIcon
import dev.mishakov.pockethub.ui.theme.OutlineIcon
import java.time.LocalDateTime
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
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

    fun provenance(): String? {
        val audit = exception?.let(OccurrenceTimingAudit::read)
        if (time == slot && audit?.edits.isNullOrEmpty()) return null
        val original = slot.format(DateTimeFormatter.ofPattern(
            if (slot.toLocalDate() == time.toLocalDate()) "HH:mm" else "d MMMM, HH:mm",
            Locale.forLanguageTag("ru-RU")
        ))
        // Only a recorded single transition can be described as "from" the original slot.
        if (audit == null || audit.earlierUnknown || audit.reopened || audit.edits.size != 1)
            return "Исходное время: $original"
        return when (audit.edits.single().state) {
            OccurrenceState.MOVED -> "Перенесено с $original"
            OccurrenceState.SNOOZED -> "Отложено с $original"
            else -> null
        }
    }
}

internal data class HomeAgenda(val today: List<HomeSlot>, val favorites: List<HomeSlot>, val done: Int)

internal fun homeAgenda(rows: List<ReminderEntity>, actions: List<ReminderOccurrenceEntity>, now: ZonedDateTime): HomeAgenda {
    val date = now.toLocalDate()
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
        val handled = item.lastHandledLocal?.let(ReminderDates::parseStorage)
        if (handled != null && handled.toLocalDate() == date &&
            exceptions.none { it.originalDateTime() == handled } && slots.none { it.slot == handled }) {
            slots += HomeSlot(item, handled, handled)
        }
        today += slots
        if (item.favorite) {
            val first = slots.minWithOrNull(order) ?: item.nextManageableTarget(now, exceptions)?.let {
                HomeSlot(item, it.slot, it.effectiveLocal, exceptions.firstOrNull { row -> row.originalDateTime() == it.slot })
            }
            if (first != null) favorites += first
        }
    }
    val done = actions.count { it.stateValue() == OccurrenceState.COMPLETED && it.effectiveDateTime()?.toLocalDate() == date }
    return HomeAgenda(today.sortedWith(order), favorites.sortedWith(order), done)
}

private data class HomeEntry(
    val item: ReminderEntity, val occurrence: HomeSlot? = null,
    val closed: ReminderOccurrenceEntity? = null
)

@Composable
internal fun HomeReminders(
    rows: List<ReminderEntity>,
    controller: ReminderOccurrenceController,
    revision: Int,
    series: ReminderSeriesActions
) {
    val context = LocalContext.current
    val flow = remember(controller) { controller.observeAll() }
    val actions by flow.collectAsState(initial = emptyList())
    var now by remember(revision, rows, actions) { mutableStateOf(ZonedDateTime.now()) }
    DisposableEffect(context, revision, rows, actions) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) { now = ZonedDateTime.now() }
        }
        val filter = IntentFilter(Intent.ACTION_TIME_TICK).apply {
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
        }
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        onDispose { context.unregisterReceiver(receiver) }
    }
    val agenda = remember(rows, actions, now) { homeAgenda(rows, actions, now) }
    fun lastKnownTime(action: ReminderOccurrenceEntity) =
        action.knownDueTime() ?: action.originalDateTime()

    val closed = remember(rows, actions, now) {
        val byId = rows.associateBy { it.id }
        actions.mapNotNull { action ->
            val item = byId[action.seriesId] ?: return@mapNotNull null
            val due = lastKnownTime(action)
            if (action.stateValue()?.isDeliverable != false || due?.toLocalDate() != now.toLocalDate())
                return@mapNotNull null
            item to action
        }.sortedWith(compareBy<Pair<ReminderEntity, ReminderOccurrenceEntity>>(
            { (_, action) -> action.stateValue() == OccurrenceState.COMPLETED },
            { (_, action) -> lastKnownTime(action) },
            { (item, _) -> item.id }, { (_, action) -> action.id }
        ))
    }
    var showClosed by rememberSaveable { mutableStateOf(false) }
    val prefs = remember(context) { context.getSharedPreferences("home_reminders", Context.MODE_PRIVATE) }
    var stars by rememberSaveable { mutableStateOf(prefs.getBoolean("stars", false)) }
    var expanded by rememberSaveable(stars) { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var menu by remember { mutableStateOf<HomeEntry?>(null) }
    var quickSnooze by remember { mutableStateOf(false) }
    fun open(entry: HomeEntry, snooze: Boolean = false) {
        message = null
        quickSnooze = snooze
        menu = entry
    }
    menu?.let { entry ->
        HomeReminderMenu(entry, controller, series, quickSnooze, now) { menu = null }
    }
    if (agenda.today.isEmpty() && rows.none { it.favorite } && closed.isEmpty()) return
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
            if (!stars) Text("Выполнено: ${agenda.done} из ${agenda.done + agenda.today.size}",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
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
                        enabled, highlighted = row != null, provenance = row?.provenance()
                    ) { open(entry) }
                    if (row != null && isToday) {
                        if (row.isDue(now)) {
                            IconButton(enabled = enabled, onClick = { open(entry, snooze = true) },
                                modifier = Modifier.testTag("home-snooze-${row.item.id}-${row.slot}")) {
                                OutlineIcon(HubIcon.CLOCK, "Отложить: ${row.item.title}")
                            }
                        }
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
            if (!stars && closed.isNotEmpty()) {
                TextButton(onClick = { showClosed = !showClosed }, modifier = Modifier.testTag("home-closed")) {
                    Text(if (showClosed) "Скрыть завершённые" else "Выполненные и пропущенные (${closed.size})")
                }
                if (showClosed) closed.forEach { (item, action) ->
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                        val label = if (action.stateValue() == OccurrenceState.COMPLETED) "Выполнено" else "Пропущено"
                        val due = action.knownDueTime()
                        val subtitle = due?.format(DateTimeFormatter.ofPattern("HH:mm"))
                            ?.let { "$it · $label" } ?: "$label · время неизвестно"
                        HomeActionLabel(
                            item, subtitle,
                            "home-closed-actions-${action.id}", enabled, highlighted = false
                        ) { open(HomeEntry(item, closed = action)) }
                        if (item.explicitlyActive && due != null) IconButton(enabled = enabled, onClick = { runAction {
                            message = controller.restore(action).message
                        } }, modifier = Modifier.testTag("home-restore-${action.id}")) {
                            OutlineIcon(HubIcon.RESET, "Вернуть в дела: ${item.title}")
                        }
                    }
                }
            }
            message?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        }
    }
}

@Composable
private fun RowScope.HomeActionLabel(
    item: ReminderEntity, subtitle: String, tag: String, enabled: Boolean, highlighted: Boolean, provenance: String? = null, onClick: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.weight(1f).testTag(tag)
            .clickable(enabled = enabled, role = Role.Button, onClickLabel = "Действия с напоминанием", onClick = onClick)
            .heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(item.title, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
            if (provenance != null) Text(
                provenance, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant
            )
            ReminderTimeLine(subtitle, item.repeatLabel(), if (highlighted) colors.primary else colors.onSurfaceVariant,
                onHome = true)
        }
        OutlineIcon(HubIcon.CHEVRON, size = 18.dp, color = colors.onSurfaceVariant)
    }
}

@Composable
private fun HomeReminderMenu(
    entry: HomeEntry,
    controller: ReminderOccurrenceController,
    series: ReminderSeriesActions,
    quickSnooze: Boolean,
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
        var showDetails by remember(entry) { mutableStateOf(false) }
        val closed = entry.closed
        val details = closed?.originalDateTime()?.let { slot ->
            ReminderOccurrenceDetails(
                type = item.scheduleSummary(), original = slot, current = closed.knownDueTime(),
                lastChange = null, changedLocal = null, audit = OccurrenceTimingAudit.read(closed),
                closedState = closed.stateValue()
            )
        }
        if (showDetails && details != null) {
            AlertDialog(
                onDismissRequest = { showDetails = false },
                title = { Text("Сведения о напоминании") },
                text = { ReminderOccurrenceDetailsContent(details) },
                confirmButton = { TextButton(onClick = { showDetails = false }) { Text("Назад") } }
            )
            return
        }
        AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text("Напоминание") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text(item.title, style = MaterialTheme.typography.titleSmall)
                    Text(item.scheduleSummary(), style = MaterialTheme.typography.bodyMedium)
                    if (details != null) TextButton(
                        onClick = { showDetails = true },
                        modifier = Modifier.fillMaxWidth().testTag("occurrence-details")
                    ) { Text("Сведения о напоминании") }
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
        listTarget = if (quickSnooze) null else OccurrenceTarget(item.id, row.slots, row.expected, item.title),
        scheduleSummary = item.scheduleSummary(),
        notificationRequest = if (quickSnooze) ReminderActionRequest(
            ReminderActionRequest.Kind.SNOOZE, item.id, row.slots, row.expected
        ) else null,
        intervals = if (row.isDue(now)) SnoozeIntervalStore.get(LocalContext.current).intervals() else emptyList(),
        seriesActions = seriesActions,
        details = ReminderOccurrenceDetails(
            type = item.scheduleSummary(), original = row.slot, current = row.time,
            lastChange = when (row.exception?.stateValue()) {
                OccurrenceState.SNOOZED -> "Отложено"
                // Legacy restore also uses MOVED. It does not prove a user move.
                else -> null
            }, changedLocal = row.exception?.changedLocal,
            audit = row.exception?.let(OccurrenceTimingAudit::read)
        ),
        onFinished = onDismiss
    )
}
