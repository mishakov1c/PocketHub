package dev.mishakov.pockethub.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.heightIn
import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.Role
import dev.mishakov.pockethub.ui.theme.HubIcon
import dev.mishakov.pockethub.ui.theme.OutlineIcon
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.ExperimentalMaterial3Api
import dev.mishakov.pockethub.data.OccurrencePlan
import dev.mishakov.pockethub.data.OccurrenceActionResult
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import dev.mishakov.pockethub.data.moveTimeProblem
import dev.mishakov.pockethub.data.OccurrenceTarget
import dev.mishakov.pockethub.model.ReminderDates
import dev.mishakov.pockethub.model.OccurrenceState
import dev.mishakov.pockethub.notifications.ReminderOccurrenceController
import java.time.LocalDateTime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class ReminderOccurrenceDetails(
    val type: String,
    val original: LocalDateTime,
    val current: LocalDateTime?,
    val lastChange: String?
)

@Composable
internal fun AgendaCommand(icon: HubIcon, tag: String, label: String, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val deleting = icon == HubIcon.DELETE
    Row(
        Modifier.fillMaxWidth().testTag(tag).clickable(role = Role.Button, onClick = onClick)
            .heightIn(min = 48.dp).padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        OutlineIcon(icon, color = if (deleting) colors.error else colors.primary, size = 21.dp)
        Text(label, color = if (deleting) colors.error else colors.onSurface, style = MaterialTheme.typography.bodyLarge)
    }
}

internal fun moveInitialTime(selected: LocalDateTime, now: java.time.ZonedDateTime): LocalDateTime {
    if (selected > now.toLocalDateTime()) return selected
    val end = now.toLocalDate().atTime(23, 59)
    val proposed = minOf(now.toLocalDateTime().plusMinutes(30).withSecond(0).withNano(0), end)
    // When there is no valid future minute today, the existing date/time
    // validation requires explicitly choosing another date.
    var candidate = proposed
    while (candidate <= end && now.zone.rules.getValidOffsets(candidate).isEmpty()) candidate = candidate.plusMinutes(1)
    return candidate.takeIf { it <= end } ?: end
}

private enum class Stage { SELECT_SLOT, MENU, SNOOZE, MOVE, CONFIRM_MOVE, SKIP, DETAILS }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ReminderOccurrenceDialogs(
    controller: ReminderOccurrenceController,
    listTarget: OccurrenceTarget?,
    notificationRequest: ReminderActionRequest?,
    intervals: List<Int>,
    scheduleSummary: String? = null,
    seriesActions: (@Composable (OccurrencePlan?) -> Unit)? = null,
    details: ReminderOccurrenceDetails? = null,
    onFinished: () -> Unit
) {
    if (notificationRequest?.kind == ReminderActionRequest.Kind.LEGACY_OPEN) {
        AlertDialog(onDismissRequest = onFinished, title = { Text("Напоминание") },
            text = { Text("Это уведомление не содержит точного срока. Откройте нужное срабатывание в списке.") },
            confirmButton = { TextButton(onClick = onFinished) { Text("Закрыть") } })
        return
    }
    val target = listTarget ?: notificationRequest?.let {
        OccurrenceTarget(it.seriesId, it.slots, it.expectedEffective, "", expectedEpoch = it.expectedEpoch)
    } ?: return
    val scope = rememberCoroutineScope()
    var stage by remember(target, notificationRequest?.kind) { mutableStateOf(Stage.MENU) }
    var snapshot by remember(target, notificationRequest?.kind) { mutableStateOf<OccurrencePlan?>(null) }
    var message by remember(target, notificationRequest?.kind) { mutableStateOf<String?>(null) }
    var busy by remember(target, notificationRequest?.kind) { mutableStateOf(false) }
    var picked by remember(target, notificationRequest?.kind) { mutableStateOf<LocalDateTime?>(null) }
    fun apply(action: suspend () -> OccurrenceActionResult) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) { action() }
                if (result.applied && result.message == null) onFinished()
                else message = result.message ?: "Не удалось изменить срабатывание."
            } finally { busy = false }
        }
    }
    fun routeSelected(current: OccurrencePlan) {
        when (notificationRequest?.kind) {
            ReminderActionRequest.Kind.OPEN -> stage = Stage.MENU
            ReminderActionRequest.Kind.LEGACY_OPEN -> Unit
            ReminderActionRequest.Kind.SNOOZE -> stage = Stage.SNOOZE
            ReminderActionRequest.Kind.MOVE -> stage = Stage.MOVE
            ReminderActionRequest.Kind.SKIP -> if (current.canSkipRemaining) stage = Stage.SKIP
                else apply { controller.skip(current) }
            null -> Unit
        }
    }
    LaunchedEffect(target, notificationRequest?.kind) {
        val current = try { withContext(Dispatchers.IO) { controller.plan(target) } }
        catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
        catch (_: Exception) {
            message = "Не удалось прочитать состояние напоминания."
            return@LaunchedEffect
        }
        if (current == null) {
            message = "Срабатывание уже изменилось. Обновите список или разрешите конфликт синхронизации."
            return@LaunchedEffect
        }
        snapshot = current
        if (notificationRequest != null && current.slots.size > 1) stage = Stage.SELECT_SLOT
        else routeSelected(current)
    }
    if (message != null) {
        AlertDialog(onDismissRequest = onFinished, title = { Text("Напоминание") },
            text = { Text(message.orEmpty()) },
            confirmButton = { TextButton(onClick = onFinished) { Text("Закрыть") } })
        return
    }
    val plan = snapshot ?: return
    val now = rememberReminderTime()
    val current = remember(plan, now) { plan.copy(now = now) }
    val choices = remember(current, intervals) { current.choices(intervals) }
    val selected = plan.selected
    fun format(time: LocalDateTime) = ReminderDates.formatDisplay(ReminderDates.formatStorage(time))
    val close = { if (!busy) onFinished() }
    when (stage) {
        Stage.SELECT_SLOT -> AlertDialog(
            onDismissRequest = close,
            title = { Text("Выберите срабатывание") },
            text = {
                Column(Modifier.testTag("notification-occurrence-choice").verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(plan.series.title, style = MaterialTheme.typography.titleMedium)
                    Text("Совпавший срок: ${format(selected)}", style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    plan.slots.sorted().forEachIndexed { index, slot ->
                        val state = plan.exceptions.firstOrNull {
                            it.scheduleEpoch == plan.series.scheduleEpoch && it.originalDateTime() == slot
                        }?.stateValue()
                        val label = when (state) {
                            OccurrenceState.MOVED -> "Перенесено с ${format(slot)}"
                            OccurrenceState.SNOOZED -> "Отложено с ${format(slot)}"
                            else -> "По расписанию: ${format(slot)}"
                        }
                        TextButton(
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                .testTag("notification-original-choice-$index"),
                            onClick = {
                                val exact = plan.selectOriginal(slot)
                                snapshot = exact
                                routeSelected(exact)
                            }
                        ) { Text(label, style = MaterialTheme.typography.bodyLarge) }
                        if (index < plan.slots.size - 1) HorizontalDivider()
                    }
                }
            },
            confirmButton = { TextButton(onClick = close) { Text("Отмена") } }
        )
        Stage.MENU -> ModalBottomSheet(onDismissRequest = close,
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
            Column(Modifier.fillMaxWidth().then(
                if (notificationRequest?.kind == ReminderActionRequest.Kind.OPEN) Modifier.testTag("notification-occurrence-menu")
                else Modifier
            ).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp)) {
                Row(Modifier.fillMaxWidth()) {
                    Text(if (listTarget != null) plan.series.title else plan.series.title + " · " + selected.format(java.time.format.DateTimeFormatter.ofPattern("HH:mm")),
                        style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f).testTag("occurrence-menu-title"))
                    TextButton(onClick = close) { Text("Закрыть") }
                }
                Text(format(selected), style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (notificationRequest?.kind == ReminderActionRequest.Kind.OPEN) {
                    if (plan.slots.any { it != selected }) Text("Исходный срок: " + plan.slots.sorted().joinToString("; ",transform = ::format),
                        modifier = Modifier.testTag("notification-original-slot"),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (scheduleSummary != null) Text(scheduleSummary, modifier = Modifier.testTag("occurrence-schedule"),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("СРАБАТЫВАНИЕ", style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(vertical = 8.dp))
                AgendaCommand(HubIcon.CHECK, "occurrence-complete", "Выполнить") { apply { controller.complete(plan) } }
                if (choices.isNotEmpty()) AgendaCommand(HubIcon.ALARM, "occurrence-snooze", "Отложить") { stage = Stage.SNOOZE }
                AgendaCommand(HubIcon.CALENDAR_CLOCK, "occurrence-move", "Перенести…") { stage = Stage.MOVE }
                AgendaCommand(HubIcon.CHEVRON, "occurrence-skip", "Пропустить срабатывание") { apply { controller.skip(plan) } }
                if (plan.canSkipRemaining) AgendaCommand(HubIcon.LIST, "occurrence-day",
                    "Пропустить оставшиеся до конца дня") { stage = Stage.SKIP }
                if (details != null) AgendaCommand(HubIcon.INFO, "occurrence-details",
                    "Сведения о напоминании") { stage = Stage.DETAILS }
                if (seriesActions != null) {
                    HorizontalDivider()
                    seriesActions.invoke(plan)
                }
            }
        }
        Stage.DETAILS -> AlertDialog(
            onDismissRequest = { stage = Stage.MENU },
            title = { Text("Сведения о напоминании") },
            text = { if (details != null) ReminderOccurrenceDetailsContent(details, plan.series.title) },
            confirmButton = { TextButton(onClick = { stage = Stage.MENU }) { Text("Назад") } }
        )
        Stage.SNOOZE -> AlertDialog(
            onDismissRequest = close, title = { Text("Отложить на") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    if (choices.isEmpty()) Text("Допустимых интервалов нет. Выберите перенос.")
                    choices.forEach { (minutes, result) ->
                        TextButton(modifier = Modifier.fillMaxWidth().testTag("snooze-choice-$minutes"),
                            onClick = { apply { controller.snooze(plan, minutes, result) } }) {
                            Text("$minutes мин → ${format(result)}")
                        }
                    }
                }
            }, confirmButton = { TextButton(onClick = close) { Text("Отмена") } }
        )
        Stage.MOVE -> {
            // The date is chosen once when the form opens. A clock tick never moves the draft.
            val initial = remember(target) { moveInitialTime(selected, now) }
            var date by remember(target, notificationRequest?.kind) { mutableStateOf(initial.toLocalDate()) }
            ReminderTimeDialog(
                initialHour = initial.hour, initialMinute = initial.minute, title = "Перенести",
                dateControls = { MoveDateControls(date, now.toLocalDate()) { date = it } },
                validate = { hour, minute -> moveTimeProblem(date.atTime(hour, minute), selected, now) },
                onDismiss = close,
                onConfirm = { hour, minute ->
                    val time = date.atTime(hour, minute)
                    if (plan.warnings(time).isEmpty()) apply { controller.move(plan, time, false) }
                    else { picked = time; stage = Stage.CONFIRM_MOVE }
                }
            )
        }
        Stage.CONFIRM_MOVE -> {
            val time = requireNotNull(picked)
            AlertDialog(onDismissRequest = close, title = { Text("Перенести на ${format(time)}?") },
                text = { Text(plan.warnings(time).joinToString(" ")) },
                confirmButton = { TextButton(modifier = Modifier.testTag("move-confirm"),
                    onClick = { apply { controller.move(plan, time, true) } }) { Text("Перенести") } },
                dismissButton = { TextButton(onClick = close) { Text("Отмена") } })
        }
        Stage.SKIP -> AlertDialog(onDismissRequest = close, title = { Text("Пропустить до конца дня?") },
            text = { Text("Начиная с ${format(selected)}. Количество дел — ${plan.remaining.size}.") },
            confirmButton = { TextButton(modifier = Modifier.testTag("skip-day"),
                onClick = { apply { controller.skipRemainingToday(plan) } }) { Text("До конца дня") } },
            dismissButton = { Row {
                if (notificationRequest != null) TextButton(modifier = Modifier.testTag("skip-one"),
                    onClick = { apply { controller.skip(plan) } }) { Text("Только это") }
                TextButton(onClick = close) { Text("Отмена") }
            } })
    }
}

@Composable
internal fun ReminderOccurrenceDetailsContent(details: ReminderOccurrenceDetails, title: String? = null) {
    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (title != null) Text(title)
        Text(details.type)
        if (details.original != details.current) Text("Исходное: " + ReminderDates.formatDisplay(ReminderDates.formatStorage(details.original)))
        val time = details.current?.let { ReminderDates.formatDisplay(ReminderDates.formatStorage(it)) }
        time?.let { Text("Текущее: $it") }
        details.lastChange?.let { Text(it) }
    }
}
