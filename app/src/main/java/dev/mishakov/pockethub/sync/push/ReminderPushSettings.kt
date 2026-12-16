package dev.mishakov.pockethub.sync.push

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.os.PersistableBundle
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import dev.mishakov.pockethub.data.ReminderDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun ReminderPushSettings(db: ReminderDatabase) {
    val app = LocalContext.current.applicationContext
    val generation by ReminderPushLink.changes.collectAsState()
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<String?>(null) }
    val stage by produceState(-1, generation) {
        value = withContext(Dispatchers.IO) {
            val state = ReminderPushState.read(app)
            when {
                state == null -> 0
                state.optString("endpoint").isBlank() -> 1
                else -> 2
            }
        }
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("Сигнал с ПК", style = MaterialTheme.typography.titleMedium)
        Text("Не отправляет тексты напоминаний. Требует ntfy и включённой автосинхронизации.",
            style = MaterialTheme.typography.bodySmall)
        when (stage) {
            0 -> TextButton(enabled = !busy, onClick = {
                scope.launch {
                    busy = true
                    val linked = withContext(Dispatchers.IO) {
                        db.syncDao().connection()?.spaceId?.let { ReminderPushLink.begin(app, it) } == true
                    }
                    status = if (linked) "Ждём регистрации в ntfy."
                        else "Не удалось подключить: проверьте установку ntfy и автосинхронизацию."
                    busy = false
                }
            }) { Text("Подключить ntfy") }
            1, 2 -> {
                Text(if (stage == 1) "Регистрация ещё не завершена." else "Готово к привязке AppShelf.",
                    style = MaterialTheme.typography.bodySmall)
                if (stage == 2) TextButton(enabled = !busy, onClick = {
                    scope.launch {
                        val json = withContext(Dispatchers.IO) { ReminderPushLink.exportPair(app) }
                        if (json != null) {
                            val clip = ClipData.newPlainText("PocketHub", json)
                            clip.description.extras = PersistableBundle().apply {
                                putBoolean("android.content.extra.IS_SENSITIVE", true)
                            }
                            app.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
                            status = "Скопировано. Передайте только своему ПК как секрет."
                        }
                    }
                }) { Text("Скопировать данные привязки") }
                TextButton(enabled = !busy, onClick = {
                    scope.launch {
                        withContext(Dispatchers.IO) { ReminderPushLink.revoke(app) }
                        status = "Сигнал с ПК отключён."
                    }
                }) { Text("Отключить сигнал с ПК") }
            }
        }
        status?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    }
}
