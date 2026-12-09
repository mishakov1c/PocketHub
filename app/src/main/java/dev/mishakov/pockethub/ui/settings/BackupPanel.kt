package dev.mishakov.pockethub.ui.settings

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import dev.mishakov.pockethub.data.BackupConflict
import dev.mishakov.pockethub.data.BackupContents
import dev.mishakov.pockethub.data.PocketHubBackup
import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.data.timer.TimerKeepOnStore
import dev.mishakov.pockethub.data.timer.TimerSignalStore
import dev.mishakov.pockethub.ui.theme.HubCard
import dev.mishakov.pockethub.ui.theme.HubSpacing
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun BackupPanel(onRestored: () -> Unit) {
    val context = LocalContext.current
    val backup = remember(context) { PocketHubBackup(context, ReminderDatabase.getInstance(context)) }
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var message by rememberSaveable { mutableStateOf<String?>(null) }
    var pending by remember { mutableStateOf<BackupContents?>(null) }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) scope.launch {
            busy = true
            message = null
            try {
                val data = backup.export()
                withContext(Dispatchers.IO) {
                    requireNotNull(context.contentResolver.openOutputStream(uri, "wt")).use { it.write(data) }
                }
                message = "Резервная копия сохранена."
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                message = "Не удалось записать резервную копию."
            } finally {
                busy = false
            }
        }
    }
    val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            busy = true
            message = null
            try {
                pending = withContext(Dispatchers.IO) {
                    requireNotNull(context.contentResolver.openInputStream(uri)).use { PocketHubBackup.read(it) }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                message = "Не удалось прочитать резервную копию PocketHub."
            } finally {
                busy = false
            }
        }
    }
    HubCard(Modifier.fillMaxWidth().padding(horizontal = HubSpacing.page)) {
        Column(Modifier.padding(HubSpacing.card), verticalArrangement = Arrangement.spacedBy(HubSpacing.gap)) {
            Text("Перенос данных", style = MaterialTheme.typography.titleMedium)
            Text("Выберите локальный файл. В копии хранятся напоминания, пресеты и настройки.")
            TextButton(enabled = !busy, onClick = { export.launch("PocketHub-backup.json") }) {
                Text("Экспортировать данные")
            }
            TextButton(enabled = !busy, onClick = { open.launch(arrayOf("application/json", "text/plain", "application/octet-stream")) }) {
                Text("Импортировать данные")
            }
            message?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
        }
    }
    pending?.let { contents ->
        AlertDialog(
            onDismissRequest = { pending = null },
            title = { Text("Импорт данных PocketHub") },
            text = {
                Text(
                    "Напоминания: ${contents.reminders.size}. Пресеты Табаты: ${contents.presets.size}. " +
                        "Настройки тоже будут перенесены. При конфликте существующие данные останутся прежними."
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    pending = null
                    scope.launch {
                        busy = true
                        try {
                            backup.restore(contents)
                            TimerSignalStore.get(context).reload()
                            TimerKeepOnStore.get(context).reload()
                            onRestored()
                            message = "Импорт завершён. Сверьте напоминания, пресеты и настройки."
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: BackupConflict) {
                            message = "Есть отличающиеся данные или активный таймер. Существующие данные сохранены."
                        } catch (_: Exception) {
                            message = "Не удалось импортировать данные. Резервная копия и старое приложение не изменены."
                        } finally {
                            busy = false
                        }
                    }
                }) { Text("Импортировать") }
            },
            dismissButton = { TextButton(onClick = { pending = null }) { Text("Отмена") } }
        )
    }
}
