package dev.mishakov.pockethub.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import java.time.LocalDateTime

@Composable
internal fun QuickTimeButtons(choices: List<QuickTime>, enabled: Boolean, onSelect: (QuickTime) -> Unit) {
    if (choices.isEmpty()) return
    val colors = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("Быстрый выбор времени", style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
            maxItemsInEachRow = 3
        ) {
            choices.forEach { choice ->
                Surface(
                    onClick = { onSelect(choice) }, enabled = enabled,
                    color = colors.surfaceVariant, contentColor = colors.onSurfaceVariant,
                    shape = MaterialTheme.shapes.medium
                ) {
                    Text(
                        choice.label, textAlign = TextAlign.Center, style = MaterialTheme.typography.bodyLarge,
                        modifier = Modifier.widthIn(min = 100.dp).padding(horizontal = 14.dp, vertical = 10.dp)
                    )
                }
            }
        }
    }
}

@Composable
internal fun QuickTimesSettings(initial: List<QuickTime>, dismiss: () -> Unit, onApply: (List<QuickTime>) -> Unit) {
    var items by remember { mutableStateOf(initial) }
    var editing by remember { mutableStateOf<Int?>(null) }
    fun move(from: Int, to: Int) {
        items = items.toMutableList().apply { add(to, removeAt(from)) }
    }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text("Быстрый выбор времени") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("Только на этом устройстве. Нажмите на время, чтобы изменить кнопку.")
                items.forEachIndexed { index, choice ->
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        TextButton(onClick = { editing = index }, modifier = Modifier.weight(1f)) { Text(choice.label) }
                        fun description(action: String) = Modifier.widthIn(min = 48.dp, max = 48.dp)
                            .semantics { contentDescription = "$action ${choice.label}" }
                        TextButton(enabled = index > 0, onClick = { move(index, index - 1) },
                            modifier = description("Выше")) { Text("↑") }
                        TextButton(enabled = index < items.lastIndex, onClick = { move(index, index + 1) },
                            modifier = description("Ниже")) { Text("↓") }
                        TextButton(onClick = { items = items.filterIndexed { i, _ -> i != index } },
                            modifier = description("Удалить")) { Text("×") }
                    }
                }
                TextButton(onClick = { editing = items.size }) { Text("Добавить кнопку") }
                TextButton(onClick = { items = QuickTime.defaults }) { Text("Восстановить стандартные") }
            }
        },
        confirmButton = { TextButton(onClick = { onApply(items) }) { Text("Применить") } },
        dismissButton = { TextButton(onClick = dismiss) { Text("Отмена") } }
    )
    editing?.let { index ->
        val current = items.getOrNull(index)
        var type by remember(index) { mutableStateOf(current?.type ?: QuickTimeType.AFTER) }
        var amount by remember(index) {
            mutableStateOf(current?.takeIf { it.type == QuickTimeType.AFTER }?.minutes?.toString() ?: "15")
        }
        var time by remember(index) {
            mutableStateOf(current?.takeIf { it.type != QuickTimeType.AFTER }?.minutes ?: 540L)
        }
        var picking by remember(index) { mutableStateOf(false) }
        val minutes = if (type == QuickTimeType.AFTER) amount.toLongOrNull()?.takeIf { it > 0 } else time
        val choice = minutes?.let { QuickTime(type, it) }
        val error = when {
            choice == null -> "Укажите положительное число минут"
            choice.resolve(LocalDateTime.now(), LocalDateTime.now()) == null -> "Слишком большой интервал"
            items.filterIndexed { i, _ -> i != index }.contains(choice) -> "Такая кнопка уже есть"
            else -> null
        }
        AlertDialog(
            onDismissRequest = { editing = null },
            title = { Text(if (current == null) "Добавить кнопку" else "Изменить кнопку") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        QuickTimeType.entries.forEach { kind ->
                            FilterChip(type == kind, { type = kind }, { Text(kind.label) })
                        }
                    }
                    if (type == QuickTimeType.AFTER) {
                        OutlinedTextField(
                            value = amount,
                            onValueChange = { if (it.all(Char::isDigit)) amount = it },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            singleLine = true, label = { Text("Минуты") }, isError = error != null
                        )
                    } else {
                        TextButton(onClick = { picking = true }, modifier = Modifier.heightIn(min = 48.dp)) {
                            Text(QuickTime(QuickTimeType.CLOCK, time).label)
                        }
                    }
                    if (error != null) Text(error, color = MaterialTheme.colorScheme.error)
                    else Text("Подпись — ${choice?.label}")
                }
            },
            confirmButton = {
                TextButton(enabled = error == null, onClick = {
                    if (choice != null) {
                        items = items.toMutableList().apply {
                            if (index == size) add(choice) else set(index, choice)
                        }
                        editing = null
                    }
                }) { Text("Готово") }
            },
            dismissButton = { TextButton(onClick = { editing = null }) { Text("Отмена") } }
        )
        if (picking) ReminderTimeDialog(
            initialHour = (time / 60).toInt(), initialMinute = (time % 60).toInt(),
            onDismiss = { picking = false },
            onConfirm = { hour, minute -> time = hour * 60L + minute; picking = false }
        )
    }
}
