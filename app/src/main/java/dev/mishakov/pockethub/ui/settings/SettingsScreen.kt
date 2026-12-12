package dev.mishakov.pockethub.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import dev.mishakov.pockethub.ui.theme.HubCard
import dev.mishakov.pockethub.ui.theme.HubHeader
import dev.mishakov.pockethub.ui.theme.HubIcon
import dev.mishakov.pockethub.ui.theme.HubPreferenceRow
import dev.mishakov.pockethub.ui.theme.HubSpacing
import dev.mishakov.pockethub.update.UpdateController
import dev.mishakov.pockethub.data.timer.TimerSignalStore
import dev.mishakov.pockethub.data.timer.TimerVolumeChannel
import dev.mishakov.pockethub.timers.TimerAudio
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

@Composable
internal fun SettingsScreen(
    onBack: () -> Unit,
    versionName: String,
    updates: UpdateController?,
    permissionRevision: Int,
    timersEnabled: Boolean,
    activeTimerCount: Int,
    onTimersEnabledChange: (Boolean) -> Unit,
    onDataRestored: () -> Unit
) {
    var confirmDisable by remember { mutableStateOf(false) }

    Scaffold { insets ->
        Column(
            modifier = Modifier.fillMaxSize().padding(insets).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(HubSpacing.card)
        ) {
            HubHeader("Настройки", onBack)

            HubCard(Modifier.fillMaxWidth().padding(horizontal = HubSpacing.page)) {
                Column(modifier = Modifier.padding(HubSpacing.card), verticalArrangement = Arrangement.spacedBy(HubSpacing.gap)) {
                    Text("Модули", style = MaterialTheme.typography.titleMedium)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Напоминания", style = MaterialTheme.typography.titleSmall)
                            Text(
                                "Основной модуль, отключить нельзя",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Таймеры", style = MaterialTheme.typography.titleSmall)
                            Text(
                                if (activeTimerCount > 0) {
                                    "Активных таймеров: $activeTimerCount"
                                } else {
                                    "Помодоро и табата"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = timersEnabled,
                            onCheckedChange = { checked ->
                                if (!checked && activeTimerCount > 0) confirmDisable = true
                                else onTimersEnabledChange(checked)
                            }
                        )
                    }
                    Text(
                        "Отключение модуля не удаляет его данные и останавливает его фоновые задачи.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            TimerVolumePreference()
            ReminderSettingsPanel()
            SyncPanel()
            BackupPanel(onDataRestored)

            if (updates != null) UpdatePanel(updates, versionName, permissionRevision)

            HubCard(Modifier.fillMaxWidth().padding(horizontal = HubSpacing.page).padding(bottom = HubSpacing.page)) {
                Column(modifier = Modifier.padding(HubSpacing.card), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("О приложении", style = MaterialTheme.typography.titleMedium)
                    Text("PocketHub $versionName", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        "Напоминания и таймеры на этом устройстве.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }

    if (confirmDisable) {
        AlertDialog(
            onDismissRequest = { confirmDisable = false },
            title = { Text("Отключить таймеры?") },
            text = {
                Text(
                    "Активные таймеры будут остановлены, уведомления и будильники отменены. " +
                        "Пресеты и настройки сохранятся."
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmDisable = false
                    onTimersEnabledChange(false)
                }) { Text("Отключить") }
            },
            dismissButton = {
                TextButton(onClick = { confirmDisable = false }) { Text("Отмена") }
            }
        )
    }
}

@Composable
private fun TimerVolumePreference() {
    val app = LocalContext.current.applicationContext
    val store = remember(app) { TimerSignalStore.get(app) }
    val scope = rememberCoroutineScope()
    var channel by remember(store) { mutableStateOf(store.volumeChannel()) }
    var open by remember { mutableStateOf(false) }

    HubCard(Modifier.fillMaxWidth().padding(horizontal = HubSpacing.page)) {
        HubPreferenceRow(HubIcon.VOLUME, "Канал громкости таймеров", channel.title, { open = true },
            modifier = Modifier.testTag("timer-volume-channel"))
    }
    if (open) AlertDialog(
        onDismissRequest = { open = false },
        title = { Text("Канал громкости таймеров") },
        text = {
            Column(Modifier.selectableGroup()) {
                TimerVolumeChannel.entries.forEach { option ->
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(
                            selected = channel == option, role = Role.RadioButton
                        ) {
                            store.setVolumeChannel(option)
                            channel = option
                            open = false
                            scope.launch(Dispatchers.IO) { runCatching { TimerAudio.preload(app) } }
                        },
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(selected = channel == option, onClick = null)
                        Text(option.title)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { open = false }) { Text("Отмена") } }
    )
}
