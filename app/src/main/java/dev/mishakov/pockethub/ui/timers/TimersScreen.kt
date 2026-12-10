package dev.mishakov.pockethub.ui.timers

import android.content.res.Configuration
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import dev.mishakov.pockethub.data.timer.TabataSettings
import dev.mishakov.pockethub.data.timer.TabataSettingsStore
import dev.mishakov.pockethub.data.timer.TimerKeepOnStore
import dev.mishakov.pockethub.data.timer.TimerRepository
import dev.mishakov.pockethub.data.timer.TimerSignalStore
import dev.mishakov.pockethub.model.timers.PomodoroConfig
import dev.mishakov.pockethub.model.timers.TabataConfig
import dev.mishakov.pockethub.model.timers.TimerConfig
import dev.mishakov.pockethub.model.timers.TimerCue
import dev.mishakov.pockethub.model.timers.TimerKind
import dev.mishakov.pockethub.model.timers.TimerSignalSettings
import dev.mishakov.pockethub.timers.TimerFeedback
import dev.mishakov.pockethub.timers.TimerAudio
import dev.mishakov.pockethub.timers.TimerService
import dev.mishakov.pockethub.ui.theme.HubHeader
import dev.mishakov.pockethub.ui.theme.HubIcon
import dev.mishakov.pockethub.ui.theme.HubIconToggle
import dev.mishakov.pockethub.ui.theme.HubSpacing
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Timers screen. The UI renders the service snapshot and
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
    val savedSessions by repository.sessions.collectAsState(initial = emptyList())
    val liveSessions by TimerService.sessions.collectAsState()
    val completions by TimerService.completions.collectAsState()
    val pomodoroSettings by repository.pomodoroSettings.collectAsState(initial = PomodoroConfig())
    val presets by repository.tabataPresets.collectAsState(initial = emptyList())
    val tabataStore = remember(context) { TabataSettingsStore(context) }
    var tabataSettings by remember(tabataStore) { mutableStateOf(tabataStore.load()) }
    var exercisesOpen by rememberSaveable { mutableStateOf(false) }
    val tabataScroll = rememberScrollState()
    val keepOnStore = remember(context) { TimerKeepOnStore.get(context) }
    val keepOnSettings by keepOnStore.settings.collectAsState()
    LaunchedEffect(context) { withContext(Dispatchers.IO) { runCatching { TimerAudio.preload(context.applicationContext) } } }

    var tab by rememberSaveable(initialTab) { mutableIntStateOf(if (initialTab == TimerKind.TABATA) 1 else 0) }
    val kind = if (tab == 0) TimerKind.POMODORO else TimerKind.TABATA
    val settings = signalSettings[kind] ?: TimerSignalSettings()
    val keepOnEnabled = keepOnSettings[kind] ?: TimerKeepOnStore.defaultFor(kind)
    val snapshot = (liveSessions ?: savedSessions).firstOrNull { it.kind == kind } ?: completions[kind]
    val clock = rememberTimerClock(listOfNotNull(snapshot))
    val session by remember(snapshot, clock) { derivedStateOf { snapshot?.atTime(clock.longValue) } }
    KeepScreenOn(!exercisesOpen && session?.isRunning == true && keepOnEnabled)

    fun saveTabataSettings(settings: TabataSettings) {
        tabataStore.save(settings)
        tabataSettings = settings
    }

    if (exercisesOpen) {
        Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            TabataExerciseEditor(
                config = tabataSettings.config,
                onBack = { exercisesOpen = false },
                onSave = {
                    saveTabataSettings(tabataSettings.copy(config = tabataSettings.config.copy(roundNames = it)))
                    exercisesOpen = false
                }
            )
        }
        return
    }

    fun setSound(enabled: Boolean) {
        signalStore.setSoundEnabled(kind, enabled)
        if (enabled) scope.launch(Dispatchers.IO) {
            if (signalStore.settingsFor(kind).soundEnabled) {
                TimerFeedback.play(
                    context,
                    TimerCue.REST_START,
                    TimerSignalSettings(soundEnabled = true, vibrationEnabled = false)
                )
            }
        }
        if (session?.isRunning == true) TimerService.sync(context)
    }

    fun setVibration(enabled: Boolean) {
        signalStore.setVibrationEnabled(kind, enabled)
        if (session?.isRunning == true) TimerService.sync(context)
    }

    Scaffold { insets ->
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val wide = maxWidth > maxHeight
            val landscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
            val sportConfig = (session?.config as? TimerConfig.Tabata)?.values?.takeIf {
                wide && landscape && session?.isActive == true
            }
            val sportTitle = sportConfig?.let {
                "Раунд ${session?.round}/${it.rounds} · Цикл ${session?.cycle}/${it.cycles}"
            }
            Column(modifier = Modifier.fillMaxSize().padding(insets)) {
                HubHeader(sportTitle ?: "Таймеры", onBack) {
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
                    HubIconToggle(
                        iconOn = HubIcon.EYE,
                        iconOff = HubIcon.EYE_OFF,
                        enabled = keepOnEnabled,
                        descriptionOn = "Не держать экран включённым",
                        descriptionOff = "Держать экран включённым",
                        onClick = { keepOnStore.setEnabled(kind, !keepOnEnabled) }
                    )
                }
                if (sportConfig == null) TimerTabs(selected = tab, onSelect = { tab = it })
                Box(Modifier.fillMaxWidth().weight(1f)) {
                    when (tab) {
                        0 -> PomodoroScreen(
                            session = session,
                            settings = pomodoroSettings,
                            clock = clock,
                            onSaveSettings = { scope.launch { repository.savePomodoroSettings(it) } },
                            wide = wide
                        )
                        else -> TabataScreen(
                            session = session,
                            presets = presets,
                            clock = clock,
                            scrollState = tabataScroll,
                            settings = tabataSettings,
                            onSettingsChange = ::saveTabataSettings,
                            onOpenExercises = { exercisesOpen = true },
                            onSavePreset = { id, name, config -> savePreset(repository, id, name, config) },
                            onDeletePreset = { scope.launch { repository.deleteTabataPreset(it) } },
                            wide = wide,
                            sport = sportConfig != null
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun TimerTabs(selected: Int, onSelect: (Int) -> Unit) {
    val shape = MaterialTheme.shapes.medium
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = HubSpacing.page)
            .background(MaterialTheme.colorScheme.surface, shape).padding(3.dp).selectableGroup(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        TabButton(TimerKind.POMODORO, selected == 0, "timer-tab-pomodoro", Modifier.weight(1f)) { onSelect(0) }
        TabButton(TimerKind.TABATA, selected == 1, "timer-tab-tabata", Modifier.weight(1f)) { onSelect(1) }
    }
}

@Composable
private fun TabButton(
    kind: TimerKind,
    selected: Boolean,
    tag: String,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val color = if (kind == TimerKind.TABATA) MaterialTheme.colorScheme.secondary else timerAccent(kind)
    Box(
        modifier = modifier
            .testTag(tag)
            .clip(MaterialTheme.shapes.medium)
            .background(if (selected) color.copy(alpha = 0.15f) else androidx.compose.ui.graphics.Color.Transparent)
            .selectable(selected = selected, role = Role.Tab, onClick = onClick)
            .heightIn(min = 40.dp)
            .padding(vertical = 4.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            kind.title,
            style = MaterialTheme.typography.titleSmall,
            color = if (selected) color else MaterialTheme.colorScheme.onSurfaceVariant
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
