package dev.mishakov.pockethub.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.mishakov.pockethub.notifications.ReminderDeliveryMechanism
import dev.mishakov.pockethub.notifications.ReminderDiagnostics
import dev.mishakov.pockethub.notifications.SafeCloudTrace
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
    var snapshot by remember { mutableStateOf<ReminderDiagnostics.Snapshot?>(null) }
    var collectingSafeTrace by remember { mutableStateOf(SafeCloudTrace.enabled(context)) }
    var busy by remember { mutableStateOf(false) }
    var confirmingClear by remember { mutableStateOf(false) }
    var mechanism by remember { mutableStateOf(ReminderDeliveryMechanism.current(context)) }
    LaunchedEffect(revision) {
        snapshot = withContext(Dispatchers.IO) { ReminderDiagnostics.snapshot(context) }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(modifier = Modifier.fillMaxSize()) {
            Column(
                modifier = Modifier.fillMaxSize().systemBarsPadding().padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text("Диагностика уведомлений", style = MaterialTheme.typography.titleLarge)
                Text("Копируется только конец журнала. Полный журнал можно отправить файлом.")
                Text("Механизм доставки (A/B): ${mechanism.title}", style = MaterialTheme.typography.titleSmall)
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
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        enabled = snapshot != null && !busy,
                        modifier = Modifier.weight(1f),
                        onClick = {
                            context.getSystemService(ClipboardManager::class.java)
                                .setPrimaryClip(ClipData.newPlainText("PocketHub diagnostics", snapshot?.recentText.orEmpty()))
                            Toast.makeText(context, "Последние события скопированы", Toast.LENGTH_SHORT).show()
                        }
                    ) { Text("Копировать конец") }
                    OutlinedButton(
                        enabled = snapshot != null && !busy,
                        modifier = Modifier.weight(1f),
                        onClick = {
                            snapshot?.let { captured ->
                                busy = true
                                scope.launch {
                                    try {
                                        val uri = withContext(Dispatchers.IO) {
                                            ReminderDiagnostics.export(context, captured)
                                        }
                                        val share = Intent(Intent.ACTION_SEND).apply {
                                            type = "text/plain"
                                            putExtra(Intent.EXTRA_STREAM, uri)
                                            clipData = ClipData.newUri(context.contentResolver, "PocketHub diagnostics", uri)
                                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                        }
                                        context.startActivity(Intent.createChooser(share, "Отправить журнал файлом"))
                                    } catch (cancelled: CancellationException) {
                                        throw cancelled
                                    } catch (_: Exception) {
                                        Toast.makeText(context, "Не удалось отправить файл. Используйте «Копировать конец».", Toast.LENGTH_LONG).show()
                                    } finally {
                                        busy = false
                                    }
                                }
                            }
                        }
                    ) { Text("Отправить файл") }
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    TextButton(enabled = !busy, onClick = { revision++ }) { Text("Обновить") }
                    TextButton(onClick = onDismiss) { Text("Закрыть") }
                }
                TextButton(enabled = snapshot != null && !busy, onClick = { confirmingClear = true }) {
                    Text("Очистить журнал")
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(enabled = !busy, modifier = Modifier.weight(1f), onClick = {
                        busy = true
                        scope.launch {
                            try {
                                val collect = !collectingSafeTrace
                                collectingSafeTrace = withContext(Dispatchers.IO) {
                                    SafeCloudTrace.setEnabled(context, collect)
                                    SafeCloudTrace.enabled(context)
                                }
                            } finally { busy = false }
                        }
                    }) { Text(if (collectingSafeTrace) "Стоп безопасного журнала" else "Начать безопасный журнал") }
                    OutlinedButton(enabled = !busy, modifier = Modifier.weight(1f), onClick = {
                        scope.launch {
                            busy = true
                            try {
                                val uri = withContext(Dispatchers.IO) { SafeCloudTrace.export(context) }
                                val share = Intent(Intent.ACTION_SEND).apply {
                                    type = "text/plain"
                                    putExtra(Intent.EXTRA_STREAM, uri)
                                    clipData = ClipData.newUri(context.contentResolver, "PocketHub safe trace", uri)
                                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                }
                                context.startActivity(Intent.createChooser(share, "Отправить безопасный журнал"))
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                Toast.makeText(context, "Не удалось отправить безопасный журнал", Toast.LENGTH_SHORT).show()
                            } finally { busy = false }
                        }
                    }) { Text("Безопасный файл") }
                }
                val lines = remember(snapshot) { (snapshot?.recentText ?: "Загрузка…").lines() }
                LazyColumn(modifier = Modifier.weight(1f).fillMaxWidth()) {
                    items(lines) { line ->
                        Text(line, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                    }
                }
            }
        }
    }

    if (confirmingClear) {
        AlertDialog(
            onDismissRequest = { confirmingClear = false },
            title = { Text("Очистить журнал?") },
            text = {
                Text("Удалится только история диагностики. Напоминания и расписание не изменятся. " +
                    "Если журнал нужен для разбора сбоя, сначала отправьте его файлом.")
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmingClear = false
                    busy = true
                    scope.launch {
                        try {
                            snapshot = withContext(Dispatchers.IO) {
                                ReminderDiagnostics.clear(context)
                                ReminderDiagnostics.snapshot(context)
                            }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            Toast.makeText(context, "Не удалось очистить журнал", Toast.LENGTH_LONG).show()
                        } finally {
                            busy = false
                        }
                    }
                }) { Text("Очистить") }
            },
            dismissButton = {
                TextButton(onClick = { confirmingClear = false }) { Text("Отмена") }
            }
        )
    }
}
