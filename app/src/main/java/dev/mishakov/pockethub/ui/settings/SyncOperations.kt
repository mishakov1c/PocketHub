package dev.mishakov.pockethub.ui.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import dev.mishakov.pockethub.notifications.*
import dev.mishakov.pockethub.sync.SyncHealth
import dev.mishakov.pockethub.ui.theme.HubIcon
import dev.mishakov.pockethub.ui.theme.OutlineIcon
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun SyncStatus(values: Map<String, *>, pending: Long, conflicts: Int) {
    val palette = MaterialTheme.colorScheme
    val error = values[SyncHealth.LAST_RESULT] == "error"
    val status = SyncHealth.currentStatus(values, pending, conflicts)
    val label = if (error) SyncHealth.errorHeading(values) else status.substringBefore('\n')
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
        if (error) OutlineIcon(HubIcon.CLOUD_ALERT, color = palette.error, size = 20.dp)
        Text(label, modifier = Modifier.testTag("sync-status"), style = MaterialTheme.typography.titleSmall,
            color = if (error) palette.error else palette.onSurface)
    }
    if (error) Text(SyncHealth.failureDescription(values), style = MaterialTheme.typography.bodyMedium)
    if (pending > 0 && !label.startsWith("Ожидается")) {
        Text("В очереди · $pending", style = MaterialTheme.typography.bodyMedium, color = palette.onSurfaceVariant)
    }
    Text(SyncHealth.cloudDetails(values), style = MaterialTheme.typography.bodySmall,
        modifier = Modifier.testTag("sync-times"), color = palette.onSurfaceVariant)
}

@Composable
private fun TimeLine(label: String, time: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
        Text(time, style = MaterialTheme.typography.bodySmall)
    }
}

internal fun saveSyncReport(context: android.content.Context, uri: android.net.Uri, snapshot: ReminderDiagnostics.Snapshot) {
    requireNotNull(context.contentResolver.openOutputStream(uri, "wt")).bufferedWriter(Charsets.UTF_8)
        .use { it.write(snapshot.fullText) }
}

@Composable
internal fun SyncOperations(values: Map<String, *>, showingReport: Boolean) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var entries by remember { mutableStateOf<List<DeliveryEntry>>(emptyList()) }
    val history = remember(entries) { entries.filter { it.exchange != null && it.trace != null }.distinctBy { it.trace } }
    var count by rememberSaveable { mutableIntStateOf(2) }
    LaunchedEffect(values, showingReport) {
        if (showingReport) return@LaunchedEffect
        entries = withContext(Dispatchers.IO) { DeliveryJournal.read(context).entries }
    }
    Column(Modifier.fillMaxWidth().testTag("sync-exchange-details"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        TimeLine(SyncHealth.attemptLabel(values), SyncHealth.time(values[SyncHealth.ATTEMPT] as? Long ?: 0L))
        TimeLine("Полный обмен", SyncHealth.time(values[SyncHealth.LAST] as? Long ?: 0L))
        TimeLine("Последняя ошибка", SyncHealth.time(values[SyncHealth.ERROR_AT] as? Long ?: 0L))
        if (values[SyncHealth.ERROR_AT] != null)
            Text(SyncHealth.failureDescription(values), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    HorizontalDivider()
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("Журнал операций", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
        Text("Сначала новые", style = MaterialTheme.typography.bodySmall)
    }
    history.take(count).forEach { event ->
        key(event.trace) {
            val phases = remember(entries, event.trace) {
                entries.asReversed().filter { it.trace == event.trace && it.source == event.source }
                    .mapNotNull { it.stage?.title }.distinct().joinToString(" → ")
            }
            OperationCard(event, phases)
        }
    }
    if (history.isEmpty()) Text("Нет завершённых операций", style = MaterialTheme.typography.bodySmall)
    if (history.size > count) TextButton(onClick = { count += 5 }) { Text("Показать ещё") }

    fun toast(message: String) = Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
    fun report(action: suspend (ReminderDiagnostics.Snapshot) -> Unit) {
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) { deliveryReport(context).export() }
                action(result)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { toast("Не удалось выгрузить отчёт") }
        }
    }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri != null) report { snapshot ->
            withContext(Dispatchers.IO) { saveSyncReport(context, uri, snapshot) }
            toast("Обезличенный отчёт сохранён")
        }
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        TextButton(onClick = {
            report { snapshot ->
                context.getSystemService(ClipboardManager::class.java)
                    .setPrimaryClip(ClipData.newPlainText("PocketHub", snapshot.fullText))
                toast("Обезличенный отчёт скопирован")
            }
        }, modifier = Modifier.testTag("sync-copy").weight(1f)) { Text("Копировать отчёт") }
        TextButton(onClick = {
            try { save.launch("PocketHub-sync.txt") }
            catch (_: android.content.ActivityNotFoundException) { toast("Нет приложения для сохранения файла") }
        }, modifier = Modifier.testTag("sync-save").weight(1f)) { Text("Сохранить в файл") }
    }
}

@Composable
private fun OperationCard(entry: DeliveryEntry, phases: String) {
    val info = requireNotNull(entry.exchange)
    val id = requireNotNull(entry.trace).toString(16).padStart(8, '0')
    var expanded by rememberSaveable(id) { mutableStateOf(false) }
    val palette = MaterialTheme.colorScheme
    val title = when (entry.step) {
        DeliveryStep.OK -> "Полный обмен"
        DeliveryStep.PARTIAL -> "Частичный обмен"
        DeliveryStep.CONFLICT -> "Есть конфликты"
        DeliveryStep.TIMEOUT -> "Таймаут"
        else -> entry.step.title
    }
    val failed = entry.step !in setOf(DeliveryStep.OK, DeliveryStep.PARTIAL, DeliveryStep.CONFLICT, DeliveryStep.CANCEL)
    Surface(color = palette.surfaceContainerLow, shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth()
        .testTag("sync-operation").semantics { stateDescription = if (expanded) "Развёрнуто" else "Свёрнуто" }
        .clickable(role = Role.Button, onClickLabel = if (expanded) "Свернуть" else "Подробнее") { expanded = !expanded }) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(if (failed && entry.stage != null) "$title · ${entry.stage.title}" else title,
                    Modifier.weight(1f), color = if (failed) palette.error else palette.onSurface,
                    style = MaterialTheme.typography.titleSmall)
                Text(deliveryTime(entry.time).takeLast(8), style = MaterialTheme.typography.labelLarge)
            }
            Text("${info.reason.title} · ${info.duration} мс · ID $id", style = MaterialTheme.typography.bodySmall,
                color = palette.onSurfaceVariant)
            if (expanded) {
                val counters = listOf("Объектов" to info.found, "Скачано" to info.downloaded,
                    "Из кеша" to info.cached, "Запросов" to info.requests, "Применено" to info.applied,
                    "Отправлено" to info.sent, "В очереди" to info.pending, "Конфликты" to info.conflicts)
                BoxWithConstraints(Modifier.fillMaxWidth().testTag("sync-operation-details")) {
                    val columns = if (maxWidth < 300.dp || androidx.compose.ui.platform.LocalDensity.current.fontScale > 1.2f) 2 else 4
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        counters.chunked(columns).forEach { group ->
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                group.forEach { (name, value) ->
                                    Column(Modifier.weight(1f)) {
                                        Text(value?.toString() ?: "—", style = MaterialTheme.typography.titleMedium)
                                        Text(name, style = MaterialTheme.typography.labelSmall)
                                    }
                                }
                            }
                        }
                    }
                }
                if (phases.isNotEmpty()) Text(phases, style = MaterialTheme.typography.bodySmall)
                Text("Начало · ${deliveryTime(info.started)}\nПовторов · ${info.retries}" +
                    entry.stage?.let { " · ${it.title}" }.orEmpty() + info.http?.let { " · HTTP $it" }.orEmpty(),
                    style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}
