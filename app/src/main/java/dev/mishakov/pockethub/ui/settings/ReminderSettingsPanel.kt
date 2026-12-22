package dev.mishakov.pockethub.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import dev.mishakov.pockethub.data.SnoozeIntervalStore
import dev.mishakov.pockethub.model.SnoozeIntervals
import dev.mishakov.pockethub.notifications.ReminderScheduler
import dev.mishakov.pockethub.ui.ReminderDiagnosticsDialog
import dev.mishakov.pockethub.ui.theme.HubCard
import dev.mishakov.pockethub.ui.theme.HubIcon
import dev.mishakov.pockethub.ui.theme.HubPreferenceRow
import dev.mishakov.pockethub.ui.theme.HubSpacing
import dev.mishakov.pockethub.ui.theme.OutlineIcon

@Composable
internal fun ReminderSettingsPanel(scheduler: ReminderScheduler, permissionRevision: Int) {
    val app = LocalContext.current.applicationContext
    val store = remember(app) { SnoozeIntervalStore.get(app) }
    var intervals by remember(store) { mutableStateOf(store.intervals()) }
    var open by remember { mutableStateOf(false) }

    var diagnostics by remember { mutableStateOf(false) }
    val notifications = remember(scheduler, permissionRevision) { scheduler.canNotify() }
    val exact = remember(scheduler, permissionRevision) { scheduler.canScheduleExactly() }

    HubCard(Modifier.fillMaxWidth().padding(horizontal = HubSpacing.page)) {
        Column(Modifier.padding(HubSpacing.card), verticalArrangement = Arrangement.spacedBy(HubSpacing.gap)) {
            Text("Основной модуль всегда включён", style = MaterialTheme.typography.titleMedium)
            Text(
                when {
                    !notifications -> "Уведомления отключены в Android."
                    !exact -> "Уведомления разрешены, но могут приходить с задержкой."
                    else -> "Уведомления и точное расписание разрешены."
                },
                style = MaterialTheme.typography.bodyMedium
            )
            if (!notifications || !exact) {
                Text("Проверить разрешения можно в разделе «Напоминания» на главной.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            TextButton(onClick = { diagnostics = true }, modifier = Modifier.testTag("settings-notification-diagnostics")) {
                Text("Диагностика уведомлений и списков")
            }
        }
    }
    if (diagnostics) ReminderDiagnosticsDialog(scheduler, onDismiss = { diagnostics = false })

    HubCard(Modifier.fillMaxWidth().padding(horizontal = HubSpacing.page)) {
        HubPreferenceRow(
            HubIcon.CLOCK,
            "Интервалы откладывания",
            intervals.joinToString(", ") + " мин",
            onClick = { open = true },
            subtitle = "Настройка действует только на этом устройстве",
            modifier = Modifier.testTag("snooze-intervals")
        )
    }

    if (open) {
        SnoozeIntervalsDialog(
            initial = intervals,
            onDismiss = { open = false },
            onSave = { values ->
                store.save(values)
                intervals = store.intervals()
                open = false
            }
        )
    }
}

@Composable
private fun SnoozeIntervalsDialog(
    initial: List<Int>,
    onDismiss: () -> Unit,
    onSave: (List<Int>) -> Unit
) {
    var values by remember(initial) { mutableStateOf(initial) }
    var input by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    val typed = input.trim().toIntOrNull()

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Интервалы откладывания") },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    "Показываются только интервалы, допустимые для конкретного срабатывания. " +
                        "Список хранится на этом устройстве.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                values.forEach { minutes ->
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("snooze-row-$minutes"),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("$minutes мин", Modifier.weight(1f))
                        IconButton(
                            enabled = values.size > 1,
                            modifier = Modifier.testTag("snooze-remove-$minutes"),
                            onClick = {
                                error = null
                                values = values.filter { it != minutes }
                            }
                        ) {
                            OutlineIcon(HubIcon.DELETE, "Удалить $minutes мин", size = 20.dp)
                        }
                    }
                }
                Row(
                    Modifier.fillMaxWidth().padding(top = HubSpacing.gap),
                    horizontalArrangement = Arrangement.spacedBy(HubSpacing.gap),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedTextField(
                        value = input,
                        onValueChange = {
                            if (it.length <= 4 && it.all(Char::isDigit)) input = it
                            error = null
                        },
                        label = { Text("Минуты") },
                        singleLine = true,
                        isError = error != null,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f).testTag("snooze-add-input")
                    )
                    TextButton(
                        modifier = Modifier.testTag("snooze-add"),
                        onClick = {
                            when {
                                typed == null -> error = "Введите число минут."
                                !SnoozeIntervals.isAcceptable(typed) ->
                                    error = "Допустимо от 1 до ${SnoozeIntervals.MAX_MINUTES} минут."
                                typed in values -> error = "Такой интервал уже есть."
                                else -> {
                                    values = (values + typed).sorted()
                                    input = ""
                                }
                            }
                        }
                    ) { Text("Добавить") }
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            TextButton(
                modifier = Modifier.testTag("snooze-done"),
                enabled = values.isNotEmpty(),
                onClick = { onSave(values) }
            ) { Text("Готово") }
        },
        dismissButton = {
            Row {
                TextButton(
                    modifier = Modifier.testTag("snooze-restore"),
                    onClick = {
                        values = SnoozeIntervals.DEFAULTS
                        error = null
                    }
                ) { Text("Стандартные") }
                TextButton(onClick = onDismiss) { Text("Отмена") }
            }
        }
    )
}
