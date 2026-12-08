package dev.mishakov.pockethub.ui.timers

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import dev.mishakov.pockethub.model.timers.PomodoroConfig
import dev.mishakov.pockethub.model.timers.TimerConfig
import dev.mishakov.pockethub.model.timers.TimerPhase
import dev.mishakov.pockethub.model.timers.TimerSession
import dev.mishakov.pockethub.timers.TimerService
import androidx.compose.ui.platform.LocalContext
import dev.mishakov.pockethub.ui.theme.HubSpacing
import kotlinx.coroutines.launch

@Composable
fun PomodoroScreen(
    session: TimerSession?,
    settings: PomodoroConfig,
    nowElapsedMs: Long,
    onSaveSettings: suspend (PomodoroConfig) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var work by remember(settings) { mutableStateOf(settings.workMinutes.toString()) }
    var shortBreak by remember(settings) { mutableStateOf(settings.shortBreakMinutes.toString()) }
    var longBreak by remember(settings) { mutableStateOf(settings.longBreakMinutes.toString()) }
    var intervals by remember(settings) { mutableStateOf(settings.intervalsBeforeLongBreak.toString()) }
    var error by remember { mutableStateOf<String?>(null) }

    fun parsedConfig(): PomodoroConfig? {
        val config = PomodoroConfig(
            workMinutes = work.toIntOrNull() ?: return null,
            shortBreakMinutes = shortBreak.toIntOrNull() ?: return null,
            longBreakMinutes = longBreak.toIntOrNull() ?: return null,
            intervalsBeforeLongBreak = intervals.toIntOrNull() ?: return null
        )
        return config.takeIf { it.isValid }
    }

    Column(
        modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(HubSpacing.page),
        verticalArrangement = Arrangement.spacedBy(HubSpacing.card)
    ) {
        TimerCard {
            val preview = parsedConfig() ?: settings
            val currentConfig = (session?.config as? TimerConfig.Pomodoro)?.values ?: preview
            TimerFace(session, nowElapsedMs, preview.workMinutes * 60_000L, TimerPhase.WORK, "Работа") {
                Text(
                    "Интервал ${session?.round ?: 1} из ${currentConfig.intervalsBeforeLongBreak}",
                    style = MaterialTheme.typography.bodyMedium,
                    textAlign = TextAlign.Center
                )
            }
            TimerControls(
                session,
                onStart = {
                    val config = parsedConfig()
                    if (config == null) {
                        error = "Работа: 1–240 мин, перерывы: 1–120 мин, интервалов: 1–12"
                    } else {
                        error = null
                        scope.launch { onSaveSettings(config) }
                        TimerService.start(context, TimerConfig.Pomodoro(config))
                    }
                },
                onToggle = { session?.let { toggleTimer(context, it) } },
                onReset = { session?.let { TimerService.reset(context, it.kind) } }
            )
            error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        }

        TimerCard {
            Text("Следующий запуск", style = MaterialTheme.typography.titleMedium)
            IntervalFields(
                { NumberField("Работа, мин", work, onValueChange = { work = it; error = null }, modifier = it) },
                { NumberField("Короткий, мин", shortBreak, onValueChange = { shortBreak = it; error = null }, modifier = it) }
            )
            IntervalFields(
                { NumberField("Длинный, мин", longBreak, onValueChange = { longBreak = it; error = null }, modifier = it) },
                { NumberField("Работ до длинного", intervals, onValueChange = { intervals = it; error = null }, modifier = it) }
            )
            OutlinedButton(
                onClick = {
                    val config = parsedConfig()
                    if (config == null) {
                        error = "Работа: 1–240 мин, перерывы: 1–120 мин, интервалов: 1–12"
                    } else {
                        error = null
                        scope.launch { onSaveSettings(config) }
                    }
                },
                modifier = Modifier.fillMaxWidth()
            ) { Text("Сохранить настройки") }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        }
    }
}
