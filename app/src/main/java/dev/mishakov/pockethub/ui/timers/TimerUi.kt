package dev.mishakov.pockethub.ui.timers

import android.content.Context
import android.os.SystemClock
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.LongState
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.mishakov.pockethub.model.timers.TimerKind
import dev.mishakov.pockethub.model.timers.TimerPhase
import dev.mishakov.pockethub.model.timers.TimerSession
import dev.mishakov.pockethub.model.timers.TimerStatus
import dev.mishakov.pockethub.timers.TimerService
import dev.mishakov.pockethub.ui.theme.HubCard
import dev.mishakov.pockethub.ui.theme.HubIcon
import dev.mishakov.pockethub.ui.theme.HubSpacing
import dev.mishakov.pockethub.ui.theme.LocalCycleRestColor
import dev.mishakov.pockethub.ui.theme.OutlineIcon
import kotlinx.coroutines.delay

/** Ceil to whole seconds like AppShelf: the last second is still shown as 00:01. */
fun formatRemaining(ms: Long): String {
    val totalSeconds = ((ms.coerceAtLeast(0L) + 999L) / 1000L).toInt()
    return "%02d:%02d".format(totalSeconds / 60, totalSeconds % 60)
}

internal val TimerKind.title: String
    get() = when (this) {
        TimerKind.POMODORO -> "Помодоро"
        TimerKind.TABATA -> "Табата"
    }

@Composable
internal fun rememberTimerClock(running: Boolean): LongState {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val clock = remember(running) { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(lifecycle, running) {
        if (running) lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                clock.longValue = SystemClock.elapsedRealtime()
                delay(250)
            }
        }
    }
    return clock
}

internal fun toggleTimer(context: Context, session: TimerSession) {
    when (session.status) {
        TimerStatus.RUNNING -> TimerService.pause(context, session.kind)
        TimerStatus.PAUSED -> TimerService.resume(context, session.kind)
        TimerStatus.FINISHED -> Unit
    }
}

@Composable
internal fun TimerToggleButton(session: TimerSession, onToggle: () -> Unit) {
    val playing = session.isRunning
    IconButton(onClick = onToggle) {
        OutlineIcon(
            if (playing) HubIcon.PAUSE else HubIcon.PLAY,
            "${if (playing) "Пауза" else "Продолжить"}: ${session.kind.title}"
        )
    }
}

@Composable
internal fun phaseColor(phase: TimerPhase, status: TimerStatus?) = with(MaterialTheme.colorScheme) {
    when {
        status == TimerStatus.PAUSED -> onSurfaceVariant
        status == TimerStatus.FINISHED -> secondary
        phase == TimerPhase.WORK -> secondary
        phase == TimerPhase.REST || phase == TimerPhase.LONG_REST -> tertiary
        phase == TimerPhase.CYCLE_REST -> LocalCycleRestColor.current
        else -> primary
    }
}

@Composable
internal fun TimerFace(
    session: TimerSession?,
    nowElapsed: Long,
    idleRemaining: Long,
    idlePhase: TimerPhase,
    idleTitle: String,
    details: @Composable () -> Unit
) {
    val time = formatRemaining(session?.remainingMs(nowElapsed) ?: idleRemaining)
    val color = phaseColor(session?.phase ?: idlePhase, session?.status)
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            when (session?.status) {
                TimerStatus.PAUSED -> "${session.phaseTitle()} · Пауза"
                TimerStatus.FINISHED -> "Завершено"
                else -> session?.phaseTitle() ?: idleTitle
            },
            style = MaterialTheme.typography.titleMedium,
            color = color,
            textAlign = TextAlign.Center
        )
        BoxWithConstraints(Modifier.padding(vertical = HubSpacing.gap).widthIn(max = 224.dp)) {
            val digitsSize = (maxWidth.value / (time.length * 0.78f) / LocalDensity.current.fontScale)
                .coerceAtMost(58f).sp
            Box(Modifier.width(maxWidth).aspectRatio(1f), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(
                    progress = { session?.progress(nowElapsed) ?: 0f },
                    modifier = Modifier.matchParentSize(),
                    strokeWidth = 7.dp,
                    trackColor = color.copy(alpha = 0.22f),
                    color = color
                )
                Text(
                    text = time,
                    style = MaterialTheme.typography.displayMedium,
                    fontSize = digitsSize,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1
                )
            }
        }
        details()
    }
}

@Composable
internal fun TimerControls(session: TimerSession?, onStart: () -> Unit, onToggle: () -> Unit, onReset: () -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
        if (session?.isActive == true) {
            TimerToggleButton(session, onToggle)
            IconButton(onClick = onReset) { OutlineIcon(HubIcon.RESET, "Сброс") }
        } else {
            Button(onClick = onStart) {
                OutlineIcon(HubIcon.PLAY)
                Text("Старт", Modifier.padding(start = HubSpacing.gap))
            }
        }
    }
}

@Composable
fun NumberField(
    label: String,
    value: String,
    enabled: Boolean = true,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(label, style = MaterialTheme.typography.labelMedium)
        OutlinedTextField(
            value = value,
            onValueChange = { input ->
                if (input.length <= 4 && input.all(Char::isDigit)) onValueChange(input)
            },
            enabled = enabled,
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = label }
        )
    }
}

@Composable
internal fun TimerCard(content: @Composable () -> Unit) {
    HubCard(Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(HubSpacing.card),
            verticalArrangement = Arrangement.spacedBy(HubSpacing.gap)
        ) {
            content()
        }
    }
}

@Composable
internal fun IntervalFields(first: @Composable (Modifier) -> Unit, second: @Composable (Modifier) -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        if (maxWidth >= 220.dp * LocalDensity.current.fontScale.coerceAtLeast(1f)) {
            Row(horizontalArrangement = Arrangement.spacedBy(HubSpacing.gap)) {
                first(Modifier.weight(1f))
                second(Modifier.weight(1f))
            }
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(HubSpacing.gap)) {
                first(Modifier.fillMaxWidth())
                second(Modifier.fillMaxWidth())
            }
        }
    }
}
