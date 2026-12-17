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
import androidx.compose.runtime.MutableState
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
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.UnknownHostException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONObject

private fun workoutSyncError(failure: Exception) = when (failure) {
    is WorkoutDisconnected -> "Проверьте подключение в «Настройки → Синхронизация», затем включите обмен дневника отдельно."
    is UnknownHostException, is NoRouteToHostException, is ConnectException ->
        "Не удалось подключиться к облаку. Проверьте сеть и повторите."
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
    lastExchange: MutableState<Long?>,
    refresh: Int = 0,
    controlsEnabled: Boolean = true,
    onSettings: (() -> Unit)? = null,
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

    var unavailable by remember { mutableStateOf(false) }
    var completed by remember(refresh) { mutableStateOf(false) }
    var details by remember { mutableStateOf(false) }

    fun failure(error: Exception) {
        failed = true
        unavailable = error is WorkoutDisconnected || error is UnknownHostException ||
            error is NoRouteToHostException || error is ConnectException
        message = workoutSyncError(error)
    }

    suspend fun perform(action: suspend () -> WorkoutReport?) {
        if (busy) return
        busy = true
        completed = false
        failed = false
        message = null
        try {
            // Even a failed pass can have applied local changes. Reload as before, but
            // don't display a receipt until both the exchange and the reload succeeded.
            val report = try {
                action()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                failure(error)
                conflicts = emptyList()
                null
            }
            if (report != null) {
                conflicts = report.conflicts
                message = "Получено: " + report.received + " · Отправлено: " + report.sent
            }
            val current = cloud.status()
            state = current
            onReload?.invoke()
            if (!current.enabled) lastExchange.value = null
            if (report != null && report.conflicts.isEmpty() && current.enabled &&
                current.pending == 0 && current.conflicts == 0) {
                lastExchange.value = System.currentTimeMillis()
                completed = true
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            failure(error)
        } finally {
            busy = false
        }
    }

    // Keep this outside the dialog. Tapping the cloud must not start or cancel an exchange.
    LaunchedEffect(cloud, refresh, moduleEnabled) {
        try {
            state = cloud.status()
            if (state?.enabled != true) lastExchange.value = null
            if (!settings && moduleEnabled && state?.enabled == true) perform { cloud.synchronize() }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            failure(error)
        }
    }

    fun chooseConflict() {
        if (conflicts.isNotEmpty()) choosing = true else scope.launch {
            perform { cloud.synchronize() }
            choosing = conflicts.isNotEmpty()
        }
    }

    val enabled = state?.enabled == true
    val count = state?.conflicts ?: 0
    if (!settings) {
        val status = when {
            busy -> JournalCloud.RUNNING
            failed -> if (unavailable) JournalCloud.UNAVAILABLE else JournalCloud.ERROR
            state == null -> JournalCloud.CHECKING
            !enabled || !moduleEnabled -> JournalCloud.OFF
            count > 0 -> JournalCloud.CONFLICT
            (state?.pending ?: 0) > 0 -> JournalCloud.PENDING
            completed -> JournalCloud.DONE
            else -> JournalCloud.CHECKING
        }
        WorkoutCloudButton(status, controlsEnabled) { details = true }
        if (details && !choosing) WorkoutCloudDetails(
            status, lastExchange.value, message, count,
            canRefresh = controlsEnabled && !busy && enabled && moduleEnabled,
            onRefresh = { scope.launch { perform { cloud.synchronize() } } },
            onConflict = ::chooseConflict,
            onSettings = { details = false; requireNotNull(onSettings).invoke() },
            onDismiss = { details = false }
        )
    } else Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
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
        if (enabled && moduleEnabled) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    if (count > 0) TextButton(
                        enabled = !busy, modifier = Modifier.testTag("workout-conflicts"),
                        onClick = ::chooseConflict
                    ) { Text("Конфликты: " + count, color = MaterialTheme.colorScheme.error) }
                }
                TextButton(enabled = !busy, onClick = { scope.launch { perform { cloud.synchronize() } } },
                    modifier = Modifier.testTag("workout-sync-now")) {
                    Text("Синхронизировать")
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
