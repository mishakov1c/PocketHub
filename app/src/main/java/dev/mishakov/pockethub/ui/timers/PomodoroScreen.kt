package dev.mishakov.pockethub.ui.timers

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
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
import androidx.compose.ui.unit.dp
import dev.mishakov.pockethub.model.timers.PomodoroConfig
import dev.mishakov.pockethub.model.timers.TimerConfig
import dev.mishakov.pockethub.model.timers.TimerPhase
import dev.mishakov.pockethub.model.timers.TimerSession
import dev.mishakov.pockethub.model.timers.TimerStatus
import dev.mishakov.pockethub.timers.TimerService
import androidx.compose.ui.platform.LocalContext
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
        modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        TimerCard {
            Text("Помодоро", style = MaterialTheme.typography.titleLarge)
            if (session == null || session.status == TimerStatus.FINISHED) {
                BigTimerText(formatRemaining(settings.workMinutes * 60_000L))
                Text("Работа · интервал 1 из ${settings.intervalsBeforeLongBreak}")
                Text(
                    "Настройте интервалы и нажмите «Старт».",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                BigTimerText(formatRemaining(session.remainingMs(nowElapsedMs)))
                PhaseProgress(session.progress(nowElapsedMs))
                Text(session.phaseTitle(), style = MaterialTheme.typography.titleMedium)
                RowLabeled(
                    "Интервал",
                    session.round.toString() + " из " +
                        (session.config as? TimerConfig.Pomodoro)?.values?.intervalsBeforeLongBreak.orZero()
                )
                RowLabeled("Завершено работ", session.completedWorkPhases.toString())
                if (session.status == TimerStatus.PAUSED) {
                    Text("Пауза", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                if (session == null) {
                    Button(
                        onClick = {
                            val config = parsedConfig()
                            if (config == null) {
                                error = "Проверьте интервалы: работа 1–240, перерывы 1–120, работ до длинного 1–12"
                            } else {
                                error = null
                                scope.launch { onSaveSettings(config) }
                                TimerService.start(context, TimerConfig.Pomodoro(config))
                            }
                        },
                        modifier = Modifier.weight(1f)
                    ) { Text("Старт") }
                } else {
                    OutlinedButton(
                        onClick = {
                            when (session.status) {
                                TimerStatus.RUNNING -> TimerService.pause(context, session.kind)
                                TimerStatus.PAUSED -> TimerService.resume(context, session.kind)
                                else -> Unit
                            }
                        },
                        modifier = Modifier.weight(1f)
                    ) { Text(if (session.status == TimerStatus.PAUSED) "Продолжить" else "Пауза") }
                    OutlinedButton(
                        onClick = { TimerService.reset(context, session.kind) },
                        modifier = Modifier.weight(1f)
                    ) { Text("Сброс") }
                }
            }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        }

        TimerCard {
            Text("Настройки следующего запуска", style = MaterialTheme.typography.titleMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                NumberField("Работа, мин", work, onValueChange = { work = it; error = null }, modifier = Modifier.weight(1f))
                NumberField("Короткий, мин", shortBreak, onValueChange = { shortBreak = it; error = null }, modifier = Modifier.weight(1f))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                NumberField("Длинный, мин", longBreak, onValueChange = { longBreak = it; error = null }, modifier = Modifier.weight(1f))
                NumberField("Работ до длинного", intervals, onValueChange = { intervals = it; error = null }, modifier = Modifier.weight(1f))
            }
            Text(
                "Изменения сохраняются и применятся к следующему запуску; текущий сеанс не меняется.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            OutlinedButton(
                onClick = {
                    val config = parsedConfig()
                    if (config == null) {
                        error = "Проверьте интервалы: работа 1–240, перерывы 1–120, работ до длинного 1–12"
                    } else {
                        error = null
                        scope.launch { onSaveSettings(config) }
                    }
                },
                modifier = Modifier.fillMaxWidth()
            ) { Text("Сохранить настройки") }
        }
    }
}

private fun Int?.orZero(): String = (this ?: 0).toString()
