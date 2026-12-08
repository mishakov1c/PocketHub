package dev.mishakov.pockethub.ui.timers

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import dev.mishakov.pockethub.data.timer.TabataPreset
import dev.mishakov.pockethub.data.timer.TimerRepository
import dev.mishakov.pockethub.model.timers.PomodoroConfig
import dev.mishakov.pockethub.model.timers.TabataConfig
import dev.mishakov.pockethub.model.timers.TimerKind
import android.os.SystemClock
import kotlinx.coroutines.delay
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
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val sessions by repository.sessions.collectAsState(initial = emptyList())
    val pomodoroSettings by repository.pomodoroSettings.collectAsState(initial = PomodoroConfig())
    val presets by repository.tabataPresets.collectAsState(initial = emptyList())

    var tab by remember(initialTab) { mutableIntStateOf(if (initialTab == TimerKind.TABATA) 1 else 0) }
    var nowElapsed by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    // Repaint only while this screen is visible; nothing ticks in the background.
    LaunchedEffect(Unit) {
        while (true) {
            nowElapsed = SystemClock.elapsedRealtime()
            delay(250)
        }
    }

    val pomodoro = sessions.firstOrNull { it.kind == TimerKind.POMODORO }
    val tabata = sessions.firstOrNull { it.kind == TimerKind.TABATA }

    Scaffold { insets ->
        Column(modifier = Modifier.fillMaxSize().padding(insets)) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(onClick = onBack) { Text("← Назад") }
                Text("Таймеры", style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(start = 8.dp))
            }
            PrimaryTabRow(selectedTabIndex = tab) {
                Tab(selected = tab == 0, onClick = { tab = 0 }, text = { Text("Помодоро") })
                Tab(selected = tab == 1, onClick = { tab = 1 }, text = { Text("Табата") })
            }
            when (tab) {
                0 -> PomodoroScreen(
                    session = pomodoro,
                    settings = pomodoroSettings,
                    nowElapsedMs = nowElapsed,
                    onSaveSettings = { scope.launch { repository.savePomodoroSettings(it) } }
                )
                else -> TabataScreen(
                    session = tabata,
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
