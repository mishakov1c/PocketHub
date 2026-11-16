package dev.mishakov.pockethub.ui

import android.app.DatePickerDialog
import android.app.TimePickerDialog
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import dev.mishakov.pockethub.data.ReminderEntity
import dev.mishakov.pockethub.model.ReminderDates
import dev.mishakov.pockethub.model.RepeatRule
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
fun ReminderEditorDialog(
    initial: ReminderEntity?,
    onDismiss: () -> Unit,
    onSave: suspend (ReminderEntity) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var title by remember(initial?.id) { mutableStateOf(initial?.title.orEmpty()) }
    var due by remember(initial?.id) {
        mutableStateOf(
            initial?.dueLocal?.let(ReminderDates::parseStorage)
                ?: LocalDateTime.now().plusHours(1).withMinute(0).withSecond(0).withNano(0)
        )
    }
    var repeat by remember(initial?.id) {
        mutableStateOf(RepeatRule.fromKey(initial?.repeat ?: "once"))
    }
    var dropdownOpen by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = { if (!saving) onDismiss() },
        title = { Text(if (initial == null) "Новое напоминание" else "Редактирование") },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().heightIn(max = 490.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                OutlinedTextField(
                    enabled = !saving,
                    value = title,
                    onValueChange = { if (it.length <= 120) { title = it; error = null } },
                    label = { Text("Название") },
                    placeholder = { Text("Например, тренировка") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true
                )
                Text("Дата и время", style = MaterialTheme.typography.labelLarge)

                OutlinedButton(
                    enabled = !saving,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        DatePickerDialog(
                            context,
                            { _, year, month, day ->
                                due = LocalDateTime.of(year, month + 1, day, due.hour, due.minute)
                                error = null
                            },
                            due.year, due.monthValue - 1, due.dayOfMonth
                        ).show()
                    }
                ) {
                    Text(due.toLocalDate().format(DateTimeFormatter.ofPattern("dd.MM.yyyy")))
                }

                OutlinedButton(
                    enabled = !saving,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        TimePickerDialog(
                            context,
                            { _, hour, minute ->
                                due = due.withHour(hour).withMinute(minute)
                                error = null
                            },
                            due.hour, due.minute, true
                        ).show()
                    }
                ) {
                    Text(due.toLocalTime().format(DateTimeFormatter.ofPattern("HH:mm")))
                }

                Text("Повтор", style = MaterialTheme.typography.labelLarge)
                Box {
                    OutlinedButton(
                        enabled = !saving,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = { dropdownOpen = true }
                    ) {
                        Text(repeat.title)
                    }
                    DropdownMenu(
                        expanded = dropdownOpen,
                        onDismissRequest = { dropdownOpen = false }
                    ) {
                        RepeatRule.entries.forEach { rule ->
                            DropdownMenuItem(
                                text = { Text(rule.title) },
                                onClick = {
                                    repeat = rule
                                    dropdownOpen = false
                                }
                            )
                        }
                    }
                }

                error?.let {
                    Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !saving,
                onClick = {
                    val normalizedTitle = title.trim()
                    when {
                        normalizedTitle.isEmpty() -> error = "Введите название"
                        !due.isAfter(LocalDateTime.now()) &&
                            (initial == null || ReminderDates.formatStorage(due) != initial.dueLocal) ->
                            error = "Выберите будущую дату и время"
                        else -> {
                            val item = ReminderEntity(
                                id = initial?.id ?: UUID.randomUUID().toString(),
                                title = normalizedTitle,
                                dueLocal = ReminderDates.formatStorage(due),
                                repeat = repeat.key,
                                active = initial?.active ?: true,
                                repeatDay = ReminderDates.repeatDay(repeat, due),
                                repeatMonth = ReminderDates.repeatMonth(repeat, due)
                            )
                            saving = true
                            scope.launch {
                                try {
                                    onSave(item)
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (_: Exception) {
                                    error = "Не удалось сохранить. Попробуйте ещё раз."
                                } finally {
                                    saving = false
                                }
                            }
                        }
                    }
                }
            ) { Text(if (saving) "Сохранение…" else "Сохранить") }
        },
        dismissButton = {
            TextButton(enabled = !saving, onClick = onDismiss) { Text("Отмена") }
        }
    )
}
