package dev.mishakov.pockethub.ui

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
import dev.mishakov.pockethub.data.OccurrenceTarget
import dev.mishakov.pockethub.model.ReminderDates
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

private enum class Stage { MENU, SNOOZE, DATE, TIME, CONFIRM_MOVE, SKIP, DETAILS }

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
    val target = listTarget ?: notificationRequest?.let {
        OccurrenceTarget(it.seriesId, it.slots, it.expectedEffective, "")
    } ?: return
    val scope = rememberCoroutineScope()
    var stage by remember(target) { mutableStateOf(Stage.MENU) }
    var snapshot by remember(target) { mutableStateOf<OccurrencePlan?>(null) }
    var message by remember(target) { mutableStateOf<String?>(null) }
    var busy by remember(target) { mutableStateOf(false) }
    var picked by remember(target) { mutableStateOf<LocalDateTime?>(null) }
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
    LaunchedEffect(target) {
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
        when (notificationRequest?.kind) {
            ReminderActionRequest.Kind.SNOOZE -> stage = Stage.SNOOZE
            ReminderActionRequest.Kind.MOVE -> stage = Stage.DATE
            ReminderActionRequest.Kind.SKIP -> if (current.canSkipRemaining) stage = Stage.SKIP
                else apply { controller.skip(current) }
            null -> Unit
        }
    }
    if (message != null) {
        AlertDialog(onDismissRequest = onFinished, title = { Text("Напоминание") },
            text = { Text(message.orEmpty()) },
            confirmButton = { TextButton(onClick = onFinished) { Text("Закрыть") } })
        return
    }
    val plan = snapshot ?: return
    val now = rememberReminderTime()
    val choices = remember(plan, intervals, now) { plan.copy(now = now).choices(intervals) }
    val selected = plan.selected
    fun format(time: LocalDateTime) = ReminderDates.formatDisplay(ReminderDates.formatStorage(time))
    val close = { if (!busy) onFinished() }
    when (stage) {
        Stage.MENU -> ModalBottomSheet(onDismissRequest = close,
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp)) {
                Row(Modifier.fillMaxWidth()) {
                    Text(plan.series.title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                    TextButton(onClick = close) { Text("Закрыть") }
                }
                Text("Срабатывание · ${format(selected)}", style = MaterialTheme.typography.titleSmall)
                if (scheduleSummary != null) Text(scheduleSummary, modifier = Modifier.testTag("occurrence-schedule"),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (choices.isNotEmpty()) TextButton(
                    modifier = Modifier.fillMaxWidth().testTag("occurrence-snooze"),
                    onClick = { stage = Stage.SNOOZE }
                ) { Text("Отложить") }
                if (plan.canMoveWithinDay) TextButton(
                    modifier = Modifier.fillMaxWidth().testTag("occurrence-move-day"),
                    onClick = { picked = plan.day.atTime(selected.toLocalTime()); stage = Stage.TIME }
                ) { Text(if (plan.day == now.toLocalDate()) "Перенести сегодня" else "Перенести в пределах дня") }
                TextButton(modifier = Modifier.fillMaxWidth().testTag("occurrence-move"),
                    onClick = { stage = Stage.DATE }) { Text("Перенести на другую дату") }
                TextButton(modifier = Modifier.fillMaxWidth().testTag("occurrence-complete"),
                    onClick = { apply { controller.complete(plan) } }) { Text("Выполнить") }
                TextButton(modifier = Modifier.fillMaxWidth().testTag("occurrence-skip"),
                    onClick = { apply { controller.skip(plan) } }) { Text("Пропустить срабатывание") }
                if (plan.canSkipRemaining) TextButton(modifier = Modifier.fillMaxWidth().testTag("occurrence-day"),
                    onClick = { stage = Stage.SKIP }) { Text("Пропустить оставшиеся до конца дня") }
                if (details != null) TextButton(modifier = Modifier.fillMaxWidth().testTag("occurrence-details"),
                    onClick = { stage = Stage.DETAILS }) { Text("Сведения о напоминании") }
                HorizontalDivider()
                seriesActions?.invoke(plan)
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
        Stage.DATE -> ReminderDateDialog(
            initial = maxOf(selected, now.toLocalDate().atTime(selected.toLocalTime())),
            onDismiss = close,
            onConfirm = {
                if (notificationRequest == null && it.toLocalDate() == plan.day) message = "Выберите другую дату."
                else { picked = it; stage = Stage.TIME }
            }
        )
        Stage.TIME -> {
            val date = requireNotNull(picked)
            ReminderTimeDialog(initialHour = date.hour, initialMinute = date.minute,
                onDismiss = close, onConfirm = { hour, minute ->
                    val time = date.toLocalDate().atTime(hour, minute)
                    if (plan.warnings(time).isEmpty()) apply { controller.move(plan, time, false) }
                    else { picked = time; stage = Stage.CONFIRM_MOVE }
                })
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
