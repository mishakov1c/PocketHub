package dev.mishakov.pockethub.ui.timers

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import dev.mishakov.pockethub.data.timer.TabataPreset
import dev.mishakov.pockethub.data.timer.TimerRepository
import dev.mishakov.pockethub.data.timer.TimerSignalStore
import dev.mishakov.pockethub.model.timers.PomodoroConfig
import dev.mishakov.pockethub.model.timers.TabataConfig
import dev.mishakov.pockethub.model.timers.TimerCue
import dev.mishakov.pockethub.model.timers.TimerKind
import dev.mishakov.pockethub.model.timers.TimerSignalSettings
import dev.mishakov.pockethub.timers.TimerFeedback
import dev.mishakov.pockethub.timers.TimerService
import dev.mishakov.pockethub.ui.theme.HubHeader
import dev.mishakov.pockethub.ui.theme.HubIcon
import dev.mishakov.pockethub.ui.theme.HubIconToggle
import dev.mishakov.pockethub.ui.theme.HubSpacing
import kotlinx.coroutines.launch

/**
 * Timers screen. The UI never owns timer state: it renders persisted sessions and
 * sends commands to [dev.mishakov.pockethub.timers.TimerService]. Sound and
 * vibration are per-timer preferences and are applied immediately.
 */
@Composable
fun TimersScreen(
    repository: TimerRepository,
    initialTab: TimerKind,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val signalStore = remember(context) { TimerSignalStore.get(context) }
    val signalSettings by signalStore.settings.collectAsState()
    val sessions by repository.sessions.collectAsState(initial = emptyList())
    val completions by TimerService.completions.collectAsState()
    val pomodoroSettings by repository.pomodoroSettings.collectAsState(initial = PomodoroConfig())
    val presets by repository.tabataPresets.collectAsState(initial = emptyList())

    var tab by remember(initialTab) { mutableIntStateOf(if (initialTab == TimerKind.TABATA) 1 else 0) }
    val kind = if (tab == 0) TimerKind.POMODORO else TimerKind.TABATA
    val settings = signalSettings[kind] ?: TimerSignalSettings()
    val session = sessions.firstOrNull { it.kind == kind } ?: completions[kind]
    val nowElapsed by rememberTimerClock(session?.isRunning == true)

    fun setSound(enabled: Boolean) {
        signalStore.setSoundEnabled(kind, enabled)
        if (enabled) {
            TimerFeedback.play(
                context,
                TimerCue.REST_START,
                TimerSignalSettings(soundEnabled = true, vibrationEnabled = false)
            )
        }
        if (session?.isRunning == true) TimerService.sync(context)
    }

    fun setVibration(enabled: Boolean) {
        signalStore.setVibrationEnabled(kind, enabled)
        if (session?.isRunning == true) TimerService.sync(context)
    }

    Scaffold { insets ->
        Column(modifier = Modifier.fillMaxSize().padding(insets)) {
            HubHeader("Таймеры", onBack) {
                HubIconToggle(
                    iconOn = HubIcon.VOLUME,
                    iconOff = HubIcon.VOLUME_OFF,
                    enabled = settings.soundEnabled,
                    descriptionOn = "Выключить звук",
                    descriptionOff = "Включить звук",
                    onClick = { setSound(!settings.soundEnabled) }
                )
                HubIconToggle(
                    iconOn = HubIcon.VIBRATE,
                    iconOff = HubIcon.VIBRATE_OFF,
                    enabled = settings.vibrationEnabled,
                    descriptionOn = "Выключить вибрацию",
                    descriptionOff = "Включить вибрацию",
                    onClick = { setVibration(!settings.vibrationEnabled) }
                )
            }
            TimerTabs(selected = tab, onSelect = { tab = it })
            when (tab) {
                0 -> PomodoroScreen(
                    session = session,
                    settings = pomodoroSettings,
                    nowElapsedMs = nowElapsed,
                    onSaveSettings = { scope.launch { repository.savePomodoroSettings(it) } }
                )
                else -> TabataScreen(
                    session = session,
                    presets = presets,
                    nowElapsedMs = nowElapsed,
                    onSavePreset = { id, name, config -> savePreset(repository, id, name, config) },
                    onDeletePreset = { scope.launch { repository.deleteTabataPreset(it) } }
                )
            }
        }
    }
}

@Composable
private fun TimerTabs(selected: Int, onSelect: (Int) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().selectableGroup().padding(horizontal = HubSpacing.gap),
        verticalAlignment = Alignment.CenterVertically
    ) {
        TabButton("Помодоро", selected == 0, "timer-tab-pomodoro", Modifier.weight(1f)) { onSelect(0) }
        TabButton("Табата", selected == 1, "timer-tab-tabata", Modifier.weight(1f)) { onSelect(1) }
    }
}

@Composable
private fun TabButton(
    text: String,
    selected: Boolean,
    tag: String,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Column(
        modifier = modifier
            .testTag(tag)
            .selectable(selected = selected, role = Role.Tab, onClick = onClick)
            .padding(top = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text,
            style = MaterialTheme.typography.titleSmall,
            color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(bottom = 8.dp)
        )
        Box(
            Modifier
                .fillMaxWidth()
                .height(3.dp)
                .background(if (selected) MaterialTheme.colorScheme.primary else androidx.compose.ui.graphics.Color.Transparent)
        )
    }
}

/** Returns the id of the saved preset so the screen can keep it selected. */
private suspend fun savePreset(
    repository: TimerRepository,
    id: String?,
    name: String,
    config: TabataConfig
): String? {
    return if (id == null) {
        repository.saveTabataPreset(name, config)
    } else {
        repository.saveTabataPreset(id, name, config)
        id
    }
}
