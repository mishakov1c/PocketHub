package dev.mishakov.pockethub.ui.timers

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import dev.mishakov.pockethub.data.timer.TimerRepository
import dev.mishakov.pockethub.model.timers.PomodoroConfig
import dev.mishakov.pockethub.model.timers.TabataConfig
import dev.mishakov.pockethub.model.timers.TimerKind
import dev.mishakov.pockethub.timers.TimerService
import dev.mishakov.pockethub.ui.theme.HubHeader
import kotlinx.coroutines.launch

/**
 * Timers screen. The UI never owns timer state: it renders persisted sessions and
 * sends commands to [dev.mishakov.pockethub.timers.TimerService].
 */
@Composable
fun TimersScreen(
    repository: TimerRepository,
    initialTab: TimerKind,
    onBack: () -> Unit
) {
    val scope = rememberCoroutineScope()
    val sessions by repository.sessions.collectAsState(initial = emptyList())
    val completions by TimerService.completions.collectAsState()
    val pomodoroSettings by repository.pomodoroSettings.collectAsState(initial = PomodoroConfig())
    val presets by repository.tabataPresets.collectAsState(initial = emptyList())

    var tab by remember(initialTab) { mutableIntStateOf(if (initialTab == TimerKind.TABATA) 1 else 0) }
    val kind = if (tab == 0) TimerKind.POMODORO else TimerKind.TABATA
    val session = sessions.firstOrNull { it.kind == kind } ?: completions[kind]
    val nowElapsed by rememberTimerClock(session?.isRunning == true)

    Scaffold { insets ->
        Column(modifier = Modifier.fillMaxSize().padding(insets)) {
            HubHeader("Таймеры", onBack)
            PrimaryTabRow(
                selectedTabIndex = tab,
                containerColor = MaterialTheme.colorScheme.background
            ) {
                Tab(selected = tab == 0, onClick = { tab = 0 }, text = { Text("Помодоро") })
                Tab(selected = tab == 1, onClick = { tab = 1 }, text = { Text("Табата") })
            }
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
