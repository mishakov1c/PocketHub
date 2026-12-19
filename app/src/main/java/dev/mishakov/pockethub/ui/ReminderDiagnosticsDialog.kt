package dev.mishakov.pockethub.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.ui.platform.testTag
import androidx.compose.material3.Card
import dev.mishakov.pockethub.notifications.DeliveryJournal
import dev.mishakov.pockethub.notifications.DeliveryReport
import dev.mishakov.pockethub.notifications.DiagnosticAlarm
import dev.mishakov.pockethub.notifications.deliveryReport
import dev.mishakov.pockethub.notifications.deliveryTime
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.mishakov.pockethub.notifications.ReminderDeliveryMechanism
import dev.mishakov.pockethub.notifications.ReminderDiagnostics
import dev.mishakov.pockethub.notifications.ReminderScheduler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun ReminderDiagnosticsDialog(scheduler: ReminderScheduler, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var revision by remember { mutableIntStateOf(0) }
    var report by remember { mutableStateOf<DeliveryReport?>(null) }
    var journal by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var confirmingClear by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    val app = context.applicationContext
    val details = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
    fun open(intent: Intent) {
        try {
            context.startActivity(intent)
        } catch (_: RuntimeException) {
            try { context.startActivity(details) }
            catch (_: RuntimeException) { message = "Откройте настройки PocketHub в Android." }
        }
    }
    LaunchedEffect(revision) {
        report = withContext(Dispatchers.IO) { deliveryReport(app) }
    }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(modifier = Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().systemBarsPadding().padding(16.dp)) {
                Text("Диагностика", style = MaterialTheme.typography.titleLarge)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    TextButton(onClick = { journal = !journal; revision++ }, modifier = Modifier.testTag("delivery-toggle")) {
                        Text(if (journal) "Сводка" else "Журнал")
                    }
                    TextButton(enabled = !busy, onClick = { revision++ }) { Text("Обновить") }
                    TextButton(onClick = onDismiss) { Text("Закрыть") }
                }
                message?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                val current = report
                if (current == null) {
                    Text("Загрузка…")
                } else if (journal) {
                    val snapshot = remember(current) { current.export() }
                    LazyColumn(Modifier.fillMaxWidth().weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        item {
                            Text("До ${DeliveryJournal.LIMIT} событий за ${DeliveryJournal.DAYS} дней, сначала новые. Один ID связывает этапы одной операции. " +
                                "Отчёт включает время и состояние Android без названий, адресов и данных входа.")
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                OutlinedButton(enabled = !busy, modifier = Modifier.weight(1f), onClick = {
                                    try {
                                        context.getSystemService(ClipboardManager::class.java)
                                            .setPrimaryClip(ClipData.newPlainText("PocketHub", snapshot.recentText))
                                        Toast.makeText(context, "Сводка и последние события скопированы", Toast.LENGTH_SHORT).show()
                                    } catch (_: RuntimeException) { message = "Не удалось скопировать отчёт." }
                                }) { Text("Копировать") }
                                OutlinedButton(enabled = !busy, modifier = Modifier.weight(1f), onClick = {
                                    busy = true
                                    scope.launch {
                                        try {
                                            val uri = withContext(Dispatchers.IO) { ReminderDiagnostics.export(app, snapshot) }
                                            val share = Intent(Intent.ACTION_SEND).apply {
                                                type = "text/plain"
                                                putExtra(Intent.EXTRA_STREAM, uri)
                                                clipData = ClipData.newUri(context.contentResolver, "PocketHub", uri)
                                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                            }
                                            context.startActivity(Intent.createChooser(share, "Отправить журнал"))
                                        } catch (cancelled: CancellationException) { throw cancelled }
                                        catch (_: Exception) { message = "Не удалось отправить файл." }
                                        finally { busy = false }
                                    }
                                }) { Text("Отправить файл") }
                            }
                            TextButton(enabled = !busy, onClick = { confirmingClear = true },
                                modifier = Modifier.testTag("delivery-clear")) { Text("Очистить журнал") }
                        }
                        if (current.lines.isEmpty()) item { Text("Пока нет событий") }
                        items(current.lines) { Text(it, style = MaterialTheme.typography.bodySmall) }
                    }
                } else {
                    LazyColumn(Modifier.fillMaxWidth().weight(1f).testTag("delivery-summary"),
                        verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        items(current.sections) { (title, text) ->
                            Card(Modifier.fillMaxWidth()) {
                                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text(title, style = MaterialTheme.typography.titleMedium)
                                    Text(text, style = MaterialTheme.typography.bodyMedium)
                                }
                            }
                        }
                        item {
                            Text("Настройки Android", style = MaterialTheme.typography.titleMedium)
                            TextButton(onClick = {
                                open(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                                    .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
                            }) { Text("Уведомления и каналы") }
                            if (Build.VERSION.SDK_INT >= 31) {
                                TextButton(onClick = {
                                    open(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, details.data))
                                }) { Text("Точные будильники") }
                            }
                            TextButton(onClick = { open(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }) {
                                Text("Оптимизация батареи")
                            }
                            TextButton(onClick = { open(details) }) { Text("О приложении в Android") }
                            Text("После возврата нажмите «Обновить». Проверка сигнала работает без облака. " +
                                "Повторное нажатие заменит предыдущую проверку.")
                            OutlinedButton(onClick = {
                                message = try {
                                    val due = DiagnosticAlarm.schedule(app)
                                    revision++
                                    "Тест назначен на ${deliveryTime(due)}. Возможна задержка Android."
                                } catch (_: Exception) { "Не удалось назначить тест. Проверьте разрешения уведомлений." }
                            }, modifier = Modifier.testTag("delivery-test")) {
                                Text("Тестовое напоминание через минуту")
                            }
                        }
                        if (app.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) {
                            item {
                                var mechanism by remember { mutableStateOf(ReminderDeliveryMechanism.current(app)) }
                                Text("Механизм доставки (A/B) · ${mechanism.title}", style = MaterialTheme.typography.titleSmall)
                                ReminderDeliveryMechanism.entries.forEach { entry ->
                                    OutlinedButton(
                                        enabled = !busy && entry != mechanism,
                                        modifier = Modifier.fillMaxWidth(),
                                        onClick = {
                                            ReminderDeliveryMechanism.select(context, entry)
                                            mechanism = entry
                                            busy = true
                                            scope.launch {
                                                try {
                                                    withContext(Dispatchers.IO) { scheduler.reconcile("mechanism-switch") }
                                                    revision++
                                                } catch (cancelled: CancellationException) {
                                                    throw cancelled
                                                } catch (_: Exception) {
                                                    Toast.makeText(
                                                        context,
                                                        "Не удалось обновить расписание",
                                                        Toast.LENGTH_LONG
                                                    ).show()
                                                } finally {
                                                    busy = false
                                                }
                                            }
                                        }
                                    ) {
                                        Text(if (entry == mechanism) "• ${entry.title} (активен)" else entry.title)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    if (confirmingClear) {
        AlertDialog(
            onDismissRequest = { confirmingClear = false },
            title = { Text("Очистить журнал?") },
            text = { Text("События и время последних запусков в этой сводке будут удалены. " +
                "Списки, очередь, напоминания и расписание сохранятся.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmingClear = false
                    busy = true
                    scope.launch {
                        try {
                            withContext(Dispatchers.IO) {
                                ReminderDiagnostics.clear(app)
                                DeliveryJournal.clear(app)
                            }
                            report = null
                            revision++
                            message = "Журнал очищен."
                        } catch (cancelled: CancellationException) { throw cancelled }
                        catch (_: Exception) { message = "Не удалось очистить журнал." }
                        finally { busy = false }
                    }
                }) { Text("Очистить") }
            },
            dismissButton = { TextButton(onClick = { confirmingClear = false }) { Text("Отмена") } }
        )
    }
}
