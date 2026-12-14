package dev.mishakov.pockethub.ui.workout

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import dev.mishakov.pockethub.ui.theme.HubSpacing
import dev.mishakov.pockethub.workout.IncompleteWorkoutHistory
import dev.mishakov.pockethub.workout.JournalFull
import dev.mishakov.pockethub.workout.WorkoutChanged
import dev.mishakov.pockethub.workout.WorkoutChoice
import dev.mishakov.pockethub.workout.WorkoutConflict
import dev.mishakov.pockethub.workout.WorkoutDisconnected
import dev.mishakov.pockethub.workout.WorkoutPreview
import dev.mishakov.pockethub.workout.WorkoutReport
import dev.mishakov.pockethub.workout.WorkoutSyncStatus
import dev.mishakov.pockethub.workout.workoutCloud
import dev.mishakov.pockethub.workout.workoutRecord
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONObject

private fun workoutSyncError(failure: Exception) = when (failure) {
    is WorkoutDisconnected -> "Проверьте подключение в «Настройки → Синхронизация», затем включите обмен дневника отдельно."
    is WorkoutChanged -> "Данные изменились. Обновите список и повторите выбор."
    is IncompleteWorkoutHistory -> "История в облаке неполная или изменилась. Проверьте папку и повторите."
    is JournalFull -> "Недостаточно места в дневнике. Исходные данные сохранены."
    is IllegalArgumentException -> "Проверьте формат и размер данных в облаке. Обмен остановлен."
    else -> "Обмен не завершён. Локальные изменения сохранены. Повторите позже."
}

/** The history view has no connection controls: auto and manual passes require prior explicit opt-in. */
@Composable
internal fun WorkoutSyncPanel(
    moduleEnabled: Boolean,
    refresh: Int = 0,
    onReload: (suspend () -> Unit)? = null
) {
    val context = LocalContext.current
    val cloud = remember(context) { workoutCloud(context) }
    val scope = rememberCoroutineScope()
    val settings = onReload == null
    var state by remember { mutableStateOf<WorkoutSyncStatus?>(null) }
    var preview by remember { mutableStateOf<WorkoutPreview?>(null) }
    var conflicts by remember { mutableStateOf<List<WorkoutConflict>>(emptyList()) }
    var choosing by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var failed by remember { mutableStateOf(false) }

    suspend fun perform(action: suspend () -> WorkoutReport?) {
        if (busy) return
        busy = true
        failed = false
        message = null
        try {
            val result = action()
            if (result != null) {
                conflicts = result.conflicts
                message = "Получено: " + result.received + " · Отправлено: " + result.sent
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            failed = true
            message = workoutSyncError(error)
            conflicts = emptyList()
        } finally {
            busy = false
        }
        try {
            state = cloud.status()
            onReload?.invoke()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            failed = true
            message = workoutSyncError(error)
        }
    }

    LaunchedEffect(cloud, refresh, moduleEnabled) {
        try {
            state = cloud.status()
            if (!settings && moduleEnabled && state?.enabled == true) perform { cloud.synchronize() }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            failed = true
            message = workoutSyncError(error)
        }
    }

    val enabled = state?.enabled == true
    if (!settings && !enabled && message == null) return
    val content = if (settings) Modifier.fillMaxWidth() else Modifier.fillMaxWidth().padding(horizontal = HubSpacing.page)
    Column(content, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (settings) {
            Row(
                Modifier.fillMaxWidth().testTag("workout-sync-toggle")
                    .toggleable(value = enabled, enabled = !busy && state != null && (moduleEnabled || enabled),
                        role = Role.Switch) { next ->
                        scope.launch {
                            perform {
                                if (next) preview = cloud.preview() else {
                                    cloud.disable()
                                    conflicts = emptyList()
                                    message = "Обмен выключен. На телефоне и в облаке данные останутся."
                                }
                                null
                            }
                        }
                    }.heightIn(min = 48.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Синхронизация дневника", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                Switch(checked = enabled, onCheckedChange = null, enabled = !busy && (moduleEnabled || enabled))
            }
            Text(when {
                !moduleEnabled -> "Для обмена включите дневник. Пока он скрыт, обмен приостановлен."
                enabled -> "Обмен при открытии дневника и после изменений. Резервная копия напоминаний дневник не включает."
                else -> "По умолчанию записи только на телефоне. Для обмена используется отдельная папка выбранного облака."
            }, style = MaterialTheme.typography.bodySmall)
        }
        if (enabled && moduleEnabled) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                val count = state?.conflicts ?: 0
                Column(Modifier.weight(1f)) {
                    if (count > 0) TextButton(
                        enabled = !busy, modifier = Modifier.testTag("workout-conflicts"),
                        onClick = {
                            if (conflicts.isNotEmpty()) choosing = true else scope.launch {
                                perform { cloud.synchronize() }
                                choosing = conflicts.isNotEmpty()
                            }
                        }
                    ) { Text("Конфликты: " + count, color = MaterialTheme.colorScheme.error) }
                    else if (!settings) Text("Облако", style = MaterialTheme.typography.labelLarge)
                }
                TextButton(enabled = !busy, onClick = { scope.launch { perform { cloud.synchronize() } } },
                    modifier = Modifier.testTag("workout-sync-now")) {
                    Text(if (settings) "Синхронизировать" else "Обновить")
                }
            }
        }
        if (busy || message != null) Text(
            if (busy) "Синхронизация дневника…" else message.orEmpty(),
            modifier = Modifier.testTag("workout-sync-message"), style = MaterialTheme.typography.bodySmall,
            color = if (failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
        )
    }

    preview?.let { current ->
        AlertDialog(
            onDismissRequest = { preview = null },
            title = { Text("Объединить дневники?") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(current.provider + " · папка workout-v1")
                    Text("На телефоне: " + current.local + ". В облаке: " + current.cloud +
                        ". Конфликтов: " + current.conflicts + ".")
                    Text("В облаке будут храниться названия, даты и результаты тренировок, включая предыдущие версии. " +
                        "При конфликте вы сами выберете вариант. Удаления будут передаваться другим устройствам.")
                }
            },
            confirmButton = {
                Button(enabled = moduleEnabled && !busy, modifier = Modifier.testTag("workout-sync-confirm"),
                    onClick = {
                        preview = null
                        scope.launch { perform { cloud.confirm(current) } }
                    }) { Text("Объединить и включить") }
            },
            dismissButton = { TextButton(onClick = { preview = null }) { Text("Отмена") } }
        )
    }
    if (choosing) conflicts.firstOrNull()?.let { conflict ->
        WorkoutConflictDialog(conflict, onDismiss = { choosing = false }) { selection ->
            choosing = false
            scope.launch { perform { cloud.synchronize(selection) } }
        }
    }
}

@Composable
private fun WorkoutConflictDialog(
    conflict: WorkoutConflict,
    onDismiss: () -> Unit,
    onChoose: (WorkoutChoice) -> Unit
) {
    var selected by remember(conflict) { mutableStateOf<String?>(null) }
    val chosen = conflict.variants.firstOrNull { it.id == selected }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Какую версию оставить?") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Выбор применится на всех подключённых устройствах. Старые версии останутся в облаке.")
                conflict.variants.forEachIndexed { index, event ->
                    val checked = event.id == selected
                    Row(Modifier.fillMaxWidth().testTag("workout-variant-" + index)
                        .selectable(selected = checked, role = Role.RadioButton, onClick = { selected = event.id })
                        .padding(vertical = 8.dp)) {
                        RadioButton(selected = checked, onClick = null)
                        Column(Modifier.padding(start = 12.dp)) {
                            Text(if (event.id in conflict.local) "На телефоне" else "Версия " + (index + 1),
                                style = MaterialTheme.typography.titleSmall)
                            if (event.payload == null) Text("Удалено", color = MaterialTheme.colorScheme.error)
                            else {
                                val record = JSONObject(event.payload).workoutRecord()
                                Text(workoutDate.format(record.localDate))
                                record.entries.forEach { Text(it.summary()) }
                                record.restSeconds?.let { Text("Отдых: " + it + " с") }
                                Text(record.updatedAtUtc.toString(), style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = chosen != null, modifier = Modifier.testTag("workout-resolve"),
                onClick = { chosen?.let { onChoose(WorkoutChoice(conflict, it.id)) } }) {
                Text(if (chosen != null && chosen.payload == null) "Удалить тренировку" else "Оставить версию")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Решить позже") } }
    )
}
