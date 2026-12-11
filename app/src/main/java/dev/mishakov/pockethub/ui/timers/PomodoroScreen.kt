package dev.mishakov.pockethub.ui.timers

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.LongState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import dev.mishakov.pockethub.model.timers.PomodoroConfig
import dev.mishakov.pockethub.model.timers.TimerConfig
import dev.mishakov.pockethub.model.timers.TimerKind
import dev.mishakov.pockethub.model.timers.TimerPhase
import dev.mishakov.pockethub.model.timers.TimerSession
import dev.mishakov.pockethub.timers.TimerService
import dev.mishakov.pockethub.ui.theme.HubIcon
import dev.mishakov.pockethub.ui.theme.HubDivider
import dev.mishakov.pockethub.ui.theme.HubSpacing
import kotlinx.coroutines.launch

private enum class PomodoroField { WORK, SHORT, LONG, INTERVALS }

@Composable
private fun PomodoroSettingsBlock(
    config: PomodoroConfig,
    active: Boolean,
    shown: PomodoroConfig,
    onEdit: (PomodoroField) -> Unit,
    wrapInCard: Boolean = true
) {
    val rows: @Composable () -> Unit = {
        TimerSettingRow(
            icon = HubIcon.TIMER,
            title = "Работа",
            value = "${config.workMinutes} мин",
            onClick = { onEdit(PomodoroField.WORK) }
        )
        HubDivider()
        TimerSettingRow(
            icon = HubIcon.COFFEE,
            title = "Короткий перерыв",
            value = "${config.shortBreakMinutes} мин",
            onClick = { onEdit(PomodoroField.SHORT) }
        )
        HubDivider()
        TimerSettingRow(
            icon = HubIcon.COFFEE,
            title = "Длинный перерыв",
            value = "${config.longBreakMinutes} мин",
            onClick = { onEdit(PomodoroField.LONG) }
        )
        HubDivider()
        TimerSettingRow(
            icon = HubIcon.REPEAT,
            title = "Работ до длинного",
            value = config.intervalsBeforeLongBreak.toString(),
            onClick = { onEdit(PomodoroField.INTERVALS) }
        )
    }
    if (active && shown != config) {
        Text(
            "Изменения применятся к следующему запуску",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 4.dp)
        )
    }
    if (wrapInCard) TimerSettingsCard(rows) else Column(Modifier.fillMaxWidth()) { rows() }
}

@Composable
fun PomodoroScreen(
    session: TimerSession?,
    settings: PomodoroConfig,
    clock: LongState,
    onSaveSettings: suspend (PomodoroConfig) -> Unit,
    wide: Boolean = false,
    landscape: Boolean = false
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var config by remember(settings) { mutableStateOf(settings) }
    var editing by remember { mutableStateOf<PomodoroField?>(null) }

    fun save(next: PomodoroConfig) {
        if (next == config) return
        config = next
        scope.launch { onSaveSettings(next) }
    }

    val activeConfig = (session?.config as? TimerConfig.Pomodoro)?.values
    val shown = activeConfig ?: config
    val intervals = shown.intervalsBeforeLongBreak.coerceAtLeast(1)
    val completed = session?.completedWorkPhases ?: 0
    val shownRound = if (session?.phase == TimerPhase.WORK || session == null) {
        completed % intervals + 1
    } else {
        (completed.coerceAtLeast(1) - 1) % intervals + 1
    }
    val active = session?.isActive == true
    var settingsExpanded by rememberSaveable { mutableStateOf(true) }
    LaunchedEffect(active, wide) { settingsExpanded = !active && !landscape }

    val ringBlock: @Composable () -> Unit = {
        TimerRing(
            kind = TimerKind.POMODORO,
            session = session,
            clock = clock,
            idleRemainingMs = shown.workMinutes * 60_000L,
            idleTitle = "Работа",
            detail = "Интервал $shownRound из $intervals",
            intervalDots = intervals,
            completedDots = if (session?.phase == TimerPhase.LONG_REST) intervals else completed % intervals,
            wide = wide
        )
    }

    val controlsBlock: @Composable () -> Unit = {
        TimerControls(
            kind = TimerKind.POMODORO,
            session = session,
            onStart = {
                TimerService.start(context, TimerConfig.Pomodoro(config))
            },
            onToggle = { session?.let { toggleTimer(context, it) } },
            onReset = { session?.let { TimerService.reset(context, it.kind) } },
            compact = landscape
        )
    }

    val settingsBlock: @Composable () -> Unit = {
        PomodoroSettingsBlock(config, active, shown, onEdit = { editing = it }, wrapInCard = !wide)
    }

    if (landscape) {
        Row(
            Modifier.fillMaxSize().padding(horizontal = HubSpacing.page),
            horizontalArrangement = Arrangement.spacedBy(HubSpacing.card),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(Modifier.weight(0.46f).fillMaxHeight().testTag("timer-landscape-ring-panel").padding(vertical = 8.dp), contentAlignment = Alignment.Center) { ringBlock() }
            Column(
                Modifier.weight(0.54f).verticalScroll(rememberScrollState()).testTag("timer-side-panel"),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                controlsBlock()
                CollapsibleSettingsCard(settingsExpanded, { settingsExpanded = it }) { settingsBlock() }
            }
        }
    } else if (wide) {
        Row(
            Modifier.fillMaxSize().padding(horizontal = HubSpacing.page, vertical = HubSpacing.gap),
            horizontalArrangement = Arrangement.spacedBy(HubSpacing.card)
        ) {
            Column(Modifier.weight(1f)) {
                Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) { ringBlock() }
                controlsBlock()
            }
            Column(
                Modifier.weight(1f).verticalScroll(rememberScrollState())
                    .testTag("timer-side-panel"),
                verticalArrangement = Arrangement.spacedBy(HubSpacing.card)
            ) {
                if (active) {
                    CollapsibleSettingsCard(settingsExpanded, { settingsExpanded = it }) { settingsBlock() }
                } else {
                    settingsBlock()
                }
            }
        }
    } else {
        Column(
            modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                .padding(horizontal = HubSpacing.page, vertical = HubSpacing.gap),
            verticalArrangement = Arrangement.spacedBy(HubSpacing.card)
        ) {
            ringBlock()
            controlsBlock()
            settingsBlock()
        }
    }

    when (editing) {
        PomodoroField.WORK -> ValuePickerDialog(
            title = "Работа",
            initial = config.workMinutes,
            range = 1..240,
            unit = "мин",
            quickValues = listOf(15, 25, 30, 45, 50, 60),
            quickLabel = { "$it" },
            onDismiss = { editing = null },
            onConfirm = { save(config.copy(workMinutes = it)); editing = null }
        )
        PomodoroField.SHORT -> ValuePickerDialog(
            title = "Короткий перерыв",
            initial = config.shortBreakMinutes,
            range = 1..120,
            unit = "мин",
            quickValues = listOf(5, 10, 15),
            quickLabel = { "$it" },
            onDismiss = { editing = null },
            onConfirm = { save(config.copy(shortBreakMinutes = it)); editing = null }
        )
        PomodoroField.LONG -> ValuePickerDialog(
            title = "Длинный перерыв",
            initial = config.longBreakMinutes,
            range = 1..120,
            unit = "мин",
            quickValues = listOf(15, 20, 30, 45),
            quickLabel = { "$it" },
            onDismiss = { editing = null },
            onConfirm = { save(config.copy(longBreakMinutes = it)); editing = null }
        )
        PomodoroField.INTERVALS -> ValuePickerDialog(
            title = "Работ до длинного перерыва",
            initial = config.intervalsBeforeLongBreak,
            range = 1..12,
            unit = "работ",
            onDismiss = { editing = null },
            onConfirm = { save(config.copy(intervalsBeforeLongBreak = it)); editing = null }
        )
        null -> Unit
    }
}
