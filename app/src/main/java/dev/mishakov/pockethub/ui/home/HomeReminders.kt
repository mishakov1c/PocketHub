package dev.mishakov.pockethub.ui.home

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import dev.mishakov.pockethub.data.*
import dev.mishakov.pockethub.model.OccurrenceState
import dev.mishakov.pockethub.model.ReminderDates
import dev.mishakov.pockethub.notifications.ReminderOccurrenceController
import dev.mishakov.pockethub.ui.theme.HubCard
import dev.mishakov.pockethub.ui.theme.HubIcon
import dev.mishakov.pockethub.ui.theme.OutlineIcon
import java.time.LocalDateTime
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

internal data class HomeSlot(val item: ReminderEntity, val slot: LocalDateTime, val time: LocalDateTime) {
    val slots get() = listOf(ReminderDates.formatStorage(slot))
    val expected get() = ReminderDates.formatStorage(time)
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
        val slots = item.remainingToday(now, exceptions, includeDelivered = true)
            .map { HomeSlot(item, it.originalSlot, it.effectiveLocal) }.toMutableList()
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
                HomeSlot(item, it.slot, it.effectiveLocal)
            }
            if (first != null) favorites += first
        }
    }
    val done = actions.count { it.stateValue() == OccurrenceState.COMPLETED && it.effectiveDateTime()?.toLocalDate() == date }
    return HomeAgenda(today.sortedWith(order), favorites.sortedWith(order), done)
}

@Composable
internal fun HomeReminders(repository: ReminderRepository, controller: ReminderOccurrenceController, revision: Int) {
    val context = LocalContext.current
    val rows by repository.reminders.collectAsState(initial = emptyList())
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
    val closed = remember(rows, actions, now) {
        val series = rows.associateBy { it.id }
        actions.mapNotNull { action ->
            val item = series[action.seriesId] ?: return@mapNotNull null
            val due = action.effectiveDateTime() ?: action.originalDateTime()
            if (action.stateValue()?.isDeliverable != false || due?.toLocalDate() != now.toLocalDate())
                return@mapNotNull null
            item to action
        }.sortedBy { (_, action) -> action.effectiveLocal ?: action.originalSlot }
    }
    var showClosed by rememberSaveable { mutableStateOf(false) }
    if (agenda.today.isEmpty() && agenda.favorites.isEmpty() && closed.isEmpty()) return
    val prefs = remember(context) { context.getSharedPreferences("home_reminders", Context.MODE_PRIVATE) }
    var stars by rememberSaveable { mutableStateOf(prefs.getBoolean("stars", false)) }
    var expanded by rememberSaveable(stars) { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var menu by remember { mutableStateOf<Pair<HomeSlot, List<Int>>?>(null) }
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
    val visible = if (stars) agenda.favorites else agenda.today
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
            visible.take(if (expanded) visible.size else 3).forEach { row ->
                val isToday = row.time.toLocalDate() == now.toLocalDate()
                Row(Modifier.fillMaxWidth().heightIn(min = 52.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(row.item.title, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
                        Text(row.time.format(DateTimeFormatter.ofPattern(if (isToday) "HH:mm" else "dd.MM.yyyy · HH:mm")),
                            color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodySmall)
                    }
                    if (isToday && !row.time.atZone(now.zone).isAfter(now)) {
                        IconButton(enabled = !busy, onClick = { runAction {
                            val options = controller.allowedSnoozeMinutes(row.item.id, row.slots, SnoozeIntervalStore.get(context).intervals())
                            if (options.isEmpty()) message = "Нет доступных интервалов откладывания"
                            else menu = row to options
                        } }, modifier = Modifier.testTag("home-snooze-${row.item.id}-${row.slot}")) {
                            OutlineIcon(HubIcon.CLOCK, "Отложить: ${row.item.title}")
                        }
                    }
                    if (isToday) IconButton(enabled = !busy, onClick = { runAction {
                        message = controller.complete(row.item.id, row.slots, row.expected).message
                    } }, modifier = Modifier.testTag("home-done-${row.item.id}-${row.slot}")) {
                        OutlineIcon(HubIcon.CHECK, "Выполнить: ${row.item.title}", color = MaterialTheme.colorScheme.primary)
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
                        Column(Modifier.weight(1f)) {
                            Text(item.title, style = MaterialTheme.typography.titleSmall)
                            val label = if (action.stateValue() == OccurrenceState.COMPLETED) "Выполнено" else "Пропущено"
                            Text((action.effectiveLocal ?: action.originalSlot).substring(11, 16) + " · " + label,
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        if (item.explicitlyActive) IconButton(enabled = !busy, onClick = { runAction {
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
    menu?.let { (row, options) ->
        AlertDialog(onDismissRequest = { menu = null }, title = { Text("Отложить на") },
            text = { androidx.compose.foundation.lazy.LazyColumn {
                items(options.size) { i ->
                    TextButton(modifier = Modifier.fillMaxWidth(), onClick = {
                        menu = null
                        runAction { message = controller.snooze(row.item.id, row.slots, row.expected, options[i]).message }
                    }) { Text("${options[i]} мин") }
                }
            } },
            confirmButton = { TextButton(onClick = { menu = null }) { Text("Отмена") } })
    }
}
