package dev.mishakov.pockethub.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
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
import dev.mishakov.pockethub.data.OccurrenceTimingAudit
import dev.mishakov.pockethub.model.OccurrenceState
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
    val lastChange: String?,
    val changedLocal: String?,
    val audit: OccurrenceTimingAudit? = null,
    val closedState: OccurrenceState? = null
)

private sealed interface OccurrenceStage {
    data class Menu(
        val target: OccurrenceTarget,
        val intervals: List<Int>,
        val hasOtherToday: Boolean
    ) : OccurrenceStage
    data class Details(val menu: Menu) : OccurrenceStage
    data class Snooze(val target: OccurrenceTarget, val intervals: List<Int>) : OccurrenceStage
    data class Move(val target: OccurrenceTarget) : OccurrenceStage
    data class SkipChoice(val target: OccurrenceTarget) : OccurrenceStage
    data class Message(val text: String) : OccurrenceStage
}

/**
 * One place for the occurrence action dialogs used on Home, in the reminder list
 * and from notification actions. All availability checks are repeated against
 * the current database state, not against stale notification data.
 */
@Composable
internal fun ReminderOccurrenceDialogs(
    controller: ReminderOccurrenceController,
    listTarget: OccurrenceTarget?,
    notificationRequest: ReminderActionRequest?,
    intervals: List<Int>,
    scheduleSummary: String? = null,
    seriesActions: (@Composable () -> Unit)? = null,
    details: ReminderOccurrenceDetails? = null,
    onFinished: () -> Unit
) {
    val scope = rememberCoroutineScope()
    val key = listTarget?.let { "list:${it.seriesId}:${it.slots}:${it.expectedEffective}" }
        ?: notificationRequest?.let {
            "notification:${it.kind}:${it.seriesId}:${it.slots}:${it.expectedEffective}"
        }
    var stage by remember(key) { mutableStateOf<OccurrenceStage?>(null) }

    fun targetFor(source: OccurrenceTarget?, request: ReminderActionRequest?): OccurrenceTarget? =
        source ?: request?.let {
            OccurrenceTarget(
                seriesId = it.seriesId,
                slots = it.slots,
                expectedEffective = it.expectedEffective,
                title = ""
            )
        }

    fun apply(
        action: suspend () -> dev.mishakov.pockethub.data.OccurrenceActionResult
    ) {
        scope.launch {
            val result = withContext(Dispatchers.IO) { action() }
            if (result.applied || result.stale) {
                onFinished()
            } else {
                stage = OccurrenceStage.Message(result.message ?: "Не удалось изменить срабатывание.")
            }
        }
    }

    LaunchedEffect(key) {
        if (key == null) return@LaunchedEffect
        val target = targetFor(listTarget, notificationRequest) ?: return@LaunchedEffect
        val requestKind = notificationRequest?.kind
        val allowed = try {
            withContext(Dispatchers.IO) {
                controller.allowedSnoozeMinutes(target.seriesId, target.slots, intervals)
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            stage = OccurrenceStage.Message("Не удалось прочитать состояние напоминания.")
            return@LaunchedEffect
        }
        if (requestKind == ReminderActionRequest.Kind.SNOOZE) {
            stage = if (allowed.isEmpty()) {
                OccurrenceStage.Message(
                    "Откладывание сейчас недоступно: до следующего срабатывания " +
                        "или до конца дня осталось меньше 30 минут."
                )
            } else OccurrenceStage.Snooze(target, allowed)
            return@LaunchedEffect
        }
        if (requestKind == ReminderActionRequest.Kind.MOVE) {
            stage = OccurrenceStage.Move(target)
            return@LaunchedEffect
        }
        val hasOther = try {
            withContext(Dispatchers.IO) {
                controller.hasOtherRemainingToday(
                    target.seriesId, target.slots, target.expectedEffective
                )
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            stage = OccurrenceStage.Message("Не удалось прочитать состояние напоминания.")
            return@LaunchedEffect
        }
        if (requestKind == ReminderActionRequest.Kind.SKIP) {
            if (hasOther) {
                stage = OccurrenceStage.SkipChoice(target)
            } else {
                val result = withContext(Dispatchers.IO) {
                    controller.skip(target.seriesId, target.slots, target.expectedEffective)
                }
                if (result.applied || result.stale) onFinished()
                else stage = OccurrenceStage.Message(result.message ?: "Не удалось пропустить срабатывание.")
            }
            return@LaunchedEffect
        }
        stage = OccurrenceStage.Menu(target, allowed, hasOther)
    }

    when (val current = stage) {
        null -> Unit

        is OccurrenceStage.Details -> if (details != null) AlertDialog(
            onDismissRequest = { stage = current.menu },
            title = { Text("Сведения о напоминании") },
            text = {
                ReminderOccurrenceDetailsContent(details)
            },
            confirmButton = { TextButton(onClick = { stage = current.menu }) { Text("Назад") } }
        )

        is OccurrenceStage.Menu -> AlertDialog(
            onDismissRequest = onFinished,
            title = { Text("Срабатывание напоминания") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        current.target.title.ifBlank { "Ближайшее срабатывание" },
                        style = MaterialTheme.typography.titleSmall
                    )
                    Text(
                        current.target.expectedEffective?.let { ReminderDates.formatDisplay(it) }
                            ?: "Ближайшее время",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (scheduleSummary != null) {
                        Text(scheduleSummary, modifier = Modifier.testTag("occurrence-schedule"),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (current.intervals.isNotEmpty()) {
                        TextButton(
                            modifier = Modifier.testTag("occurrence-snooze").fillMaxWidth(),
                            onClick = {
                                stage = OccurrenceStage.Snooze(current.target, current.intervals)
                            }
                        ) { Text("Отложить") }
                    }
                    TextButton(
                        modifier = Modifier.testTag("occurrence-move").fillMaxWidth(),
                        onClick = { stage = OccurrenceStage.Move(current.target) }
                    ) { Text("Перенести") }
                    TextButton(
                        modifier = Modifier.testTag("occurrence-skip").fillMaxWidth(),
                        onClick = {
                            if (current.hasOtherToday) {
                                stage = OccurrenceStage.SkipChoice(current.target)
                            } else {
                                apply {
                                    controller.skip(
                                        current.target.seriesId,
                                        current.target.slots,
                                        current.target.expectedEffective
                                    )
                                }
                            }
                        }
                    ) { Text("Пропустить") }
                    if (details != null) TextButton(
                        modifier = Modifier.testTag("occurrence-details").fillMaxWidth(),
                        onClick = { stage = OccurrenceStage.Details(current) }
                    ) { Text("Сведения о напоминании") }
                    if (seriesActions != null) {
                        HorizontalDivider()
                        seriesActions()
                    }
                }
            },
            confirmButton = { TextButton(onClick = onFinished) { Text("Закрыть") } }
        )

        is OccurrenceStage.Snooze -> AlertDialog(
            onDismissRequest = onFinished,
            title = { Text("Отложить на") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        "Показаны только интервалы, допустимые для этого срабатывания.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    current.intervals.forEach { minutes ->
                        TextButton(
                            modifier = Modifier.fillMaxWidth().testTag("snooze-choice-$minutes"),
                            onClick = {
                                apply {
                                    controller.snooze(
                                        current.target.seriesId,
                                        current.target.slots,
                                        current.target.expectedEffective,
                                        minutes
                                    )
                                }
                            }
                        ) { Text("$minutes мин") }
                    }
                }
            },
            confirmButton = { TextButton(onClick = onFinished) { Text("Отмена") } }
        )

        is OccurrenceStage.Move -> {
            val initial = current.target.expectedEffective
                ?.let(ReminderDates::parseStorage)
                ?: LocalDateTime.now().plusMinutes(10)
            var pickedDate by remember(current.target) { mutableStateOf<LocalDateTime?>(null) }
            val date = pickedDate
            if (date == null) {
                ReminderDateDialog(
                    initial = initial,
                    onDismiss = onFinished,
                    onConfirm = { pickedDate = it }
                )
            } else {
                ReminderTimeDialog(
                    initialHour = date.hour,
                    initialMinute = date.minute,
                    onDismiss = onFinished,
                    onConfirm = { hour, minute ->
                        val target = date.withHour(hour).withMinute(minute).withSecond(0).withNano(0)
                        apply {
                            controller.move(
                                current.target.seriesId,
                                current.target.slots,
                                current.target.expectedEffective,
                                target
                            )
                        }
                    }
                )
            }
        }

        is OccurrenceStage.SkipChoice -> AlertDialog(
            onDismissRequest = onFinished,
            title = { Text("Пропустить") },
            text = {
                Text(
                    "Сегодня у этой серии есть другие срабатывания. Пропустить только это " +
                        "или все оставшиеся до конца дня?"
                )
            },
            confirmButton = {
                TextButton(
                    modifier = Modifier.testTag("skip-one"),
                    onClick = {
                        apply {
                            controller.skip(
                                current.target.seriesId,
                                current.target.slots,
                                current.target.expectedEffective
                            )
                        }
                    }
                ) { Text("Только это") }
            },
            dismissButton = {
                Row {
                    TextButton(
                        modifier = Modifier.testTag("skip-day"),
                        onClick = {
                            apply {
                                controller.skipRemainingToday(
                                    current.target.seriesId,
                                    current.target.slots,
                                    current.target.expectedEffective
                                )
                            }
                        }
                    ) { Text("До конца дня") }
                    TextButton(onClick = onFinished) { Text("Отмена") }
                }
            }
        )

        is OccurrenceStage.Message -> AlertDialog(
            onDismissRequest = onFinished,
            title = { Text("Напоминание") },
            text = { Text(current.text) },
            confirmButton = { TextButton(onClick = onFinished) { Text("Закрыть") } }
        )
    }
}

@Composable
internal fun ReminderOccurrenceDetailsContent(details: ReminderOccurrenceDetails) {
    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(details.type)
        Text("Исходное: " + ReminderDates.formatDisplay(ReminderDates.formatStorage(details.original)))
        val time = details.current?.let { ReminderDates.formatDisplay(ReminderDates.formatStorage(it)) }
        when (details.closedState) {
            OccurrenceState.SKIPPED -> {
                Text("Пропущено")
                Text(time?.let { "Время до пропуска: $it" } ?: "Время до пропуска неизвестно.")
            }
            OccurrenceState.COMPLETED -> {
                Text("Выполнено")
                time?.let { Text("Время срабатывания: $it") }
            }
            else -> time?.let { Text("Текущее: $it") }
        }
        val audit = details.audit
        if (audit != null && audit.edits.isNotEmpty()) {
            Text("История изменений", style = MaterialTheme.typography.titleSmall)
            if (audit.earlierUnknown) Text("Более ранние изменения неизвестны.")
            for (edit in audit.edits) {
                val action = if (edit.state == OccurrenceState.MOVED) "Перенос" else "Откладывание"
                Text(action + ": " + ReminderDates.formatDisplay(edit.from) +
                    " → " + ReminderDates.formatDisplay(edit.to))
                Text("Изменено: " + ReminderDates.formatDisplay(edit.at),
                    style = MaterialTheme.typography.bodySmall)
            }
        } else if (details.lastChange != null) {
            Text("Последнее известное изменение", style = MaterialTheme.typography.titleSmall)
            Text(details.lastChange)
            details.changedLocal?.let { Text("Изменено: " + ReminderDates.formatDisplay(it)) }
            Text("Более ранние изменения не сохранены.", style = MaterialTheme.typography.bodySmall)
        } else {
            Text("Нет сохранённых сведений о переносах и откладываниях.",
                style = MaterialTheme.typography.bodySmall)
        }
    }
}
