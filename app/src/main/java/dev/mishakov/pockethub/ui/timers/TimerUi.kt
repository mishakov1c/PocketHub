package dev.mishakov.pockethub.ui.timers

import android.content.Context
import android.os.SystemClock
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.LongState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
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

internal val TimerKind.title: String
    get() = when (this) {
        TimerKind.POMODORO -> "Помодоро"
        TimerKind.TABATA -> "Табата"
    }

/** Ceil to whole seconds like AppShelf: the last second is still shown as 00:01. */
internal fun formatRemaining(ms: Long): String {
    val totalSeconds = ((ms.coerceAtLeast(0L) + 999L) / 1000L).toInt()
    return "%02d:%02d".format(totalSeconds / 60, totalSeconds % 60)
}

/**
 * Repaints only while a timer is running, only while the screen is started and
 * only from persisted session data. Nothing ticks in the background.
 */
@Composable
internal fun rememberTimerClock(running: Boolean): LongState {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val clock = remember(running) { androidx.compose.runtime.mutableLongStateOf(SystemClock.elapsedRealtime()) }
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

internal fun phaseIcon(phase: TimerPhase, status: TimerStatus? = null): HubIcon = when {
    status == TimerStatus.FINISHED -> HubIcon.CHECK
    status == TimerStatus.PAUSED -> HubIcon.PAUSE
    phase == TimerPhase.PREPARE -> HubIcon.HOURGLASS
    phase == TimerPhase.WORK -> HubIcon.DUMBBELL
    phase == TimerPhase.REST || phase == TimerPhase.LONG_REST -> HubIcon.COFFEE
    phase == TimerPhase.CYCLE_REST -> HubIcon.REPEAT
    else -> HubIcon.CHECK
}

/**
 * Large phase ring. The icon, phase name, remaining time and round/cycle line
 * live inside the ring, next to the progress arc.
 */
@Composable
internal fun TimerRing(
    session: TimerSession?,
    nowElapsedMs: Long,
    idleRemainingMs: Long,
    idlePhase: TimerPhase,
    idleTitle: String,
    detail: String
) {
    val phase = session?.phase ?: idlePhase
    val status = session?.status
    val color = phaseColor(phase, status)
    val time = formatRemaining(session?.remainingMs(nowElapsedMs) ?: idleRemainingMs)
    val progress = session?.progress(nowElapsedMs) ?: 0f
    val fontScale = LocalDensity.current.fontScale.coerceAtLeast(1f)
    val title = when (status) {
        TimerStatus.PAUSED -> "Пауза"
        TimerStatus.FINISHED -> "Завершено"
        else -> session?.phaseTitle() ?: idleTitle
    }

    BoxWithConstraints(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        val diameter = minOf(maxWidth, 296.dp)
        Box(Modifier.size(diameter), contentAlignment = Alignment.Center) {
            Canvas(Modifier.matchParentSize()) {
                val strokeWidth = 16.dp.toPx()
                val inset = strokeWidth / 2f
                val arcSize = Size(size.width - strokeWidth, size.height - strokeWidth)
                drawCircle(
                    color = color.copy(alpha = 0.18f),
                    radius = (size.minDimension - strokeWidth) / 2f,
                    style = Stroke(strokeWidth)
                )
                if (progress > 0f) {
                    drawArc(
                        color = color,
                        startAngle = -90f,
                        sweepAngle = 360f * progress.coerceIn(0f, 1f),
                        useCenter = false,
                        topLeft = Offset(inset, inset),
                        size = arcSize,
                        style = Stroke(strokeWidth, cap = StrokeCap.Round)
                    )
                }
            }
            Column(
                modifier = Modifier.padding(horizontal = 42.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                OutlineIcon(phaseIcon(phase, status), color = color, size = 24.dp)
                Spacer(Modifier.height(6.dp))
                Text(
                    title,
                    style = MaterialTheme.typography.labelLarge,
                    color = color,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center
                )
                Text(
                    time,
                    fontSize = (58f / fontScale).sp,
                    lineHeight = (62f / fontScale).sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    softWrap = false,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.semantics { contentDescription = "Осталось $time" }
                )
                Text(
                    detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center
                )
            }
        }
    }
}

@Composable
internal fun TimerToggleButton(session: TimerSession, onToggle: () -> Unit) {
    val playing = session.isRunning
    FilledTonalIconButton(onClick = onToggle, modifier = Modifier.size(48.dp)) {
        OutlineIcon(
            if (playing) HubIcon.PAUSE else HubIcon.PLAY,
            "${if (playing) "Пауза" else "Продолжить"}: ${session.kind.title}"
        )
    }
}

/** Accent start/pause button plus a quieter reset control. */
@Composable
internal fun TimerControls(
    session: TimerSession?,
    onStart: () -> Unit,
    onToggle: () -> Unit,
    onReset: () -> Unit
) {
    val active = session?.isActive == true
    val running = session?.status == TimerStatus.RUNNING
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (active) {
            FilledTonalIconButton(
                onClick = onReset,
                modifier = Modifier.size(52.dp),
                colors = IconButtonDefaults.filledTonalIconButtonColors(
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer
                )
            ) {
                OutlineIcon(HubIcon.RESET, "Сброс")
            }
            Spacer(Modifier.width(14.dp))
        }
        Button(
            onClick = if (active) onToggle else onStart,
            shape = RoundedCornerShape(50),
            modifier = Modifier.heightIn(min = 60.dp).widthIn(min = 176.dp, max = 240.dp)
        ) {
            OutlineIcon(
                if (running) HubIcon.PAUSE else HubIcon.PLAY,
                size = 26.dp,
                color = LocalContentColor.current
            )
            Spacer(Modifier.width(10.dp))
            Text(
                when {
                    running -> "Пауза"
                    session?.status == TimerStatus.PAUSED -> "Продолжить"
                    else -> "Старт"
                },
                style = MaterialTheme.typography.titleMedium
            )
        }
    }
}

@Composable
internal fun TimerSettingsCard(content: @Composable () -> Unit) {
    HubCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(vertical = HubSpacing.gap), content = { content() })
    }
}

/**
 * One compact settings line: icon, title, value and a chevron. The value is
 * edited in a focused dialog instead of an always-open text field.
 */
@Composable
internal fun TimerSettingRow(
    icon: HubIcon,
    title: String,
    value: String,
    onClick: () -> Unit,
    enabled: Boolean = true,
    subtitle: String? = null
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("setting-$title")
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = HubSpacing.card, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(36.dp)
                .background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f), CircleShape),
            contentAlignment = Alignment.Center
        ) {
            OutlineIcon(
                icon,
                size = 20.dp,
                color = if (enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Column(
            modifier = Modifier.weight(1f).padding(horizontal = 12.dp),
            verticalArrangement = Arrangement.spacedBy(1.dp)
        ) {
            Text(
                title,
                style = MaterialTheme.typography.bodyLarge,
                color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant
            )
            subtitle?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Text(
            value,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Spacer(Modifier.width(4.dp))
        OutlineIcon(
            HubIcon.CHEVRON,
            size = 18.dp,
            color = if (enabled) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.outlineVariant
        )
    }
}

@Composable
internal fun NumberSettingDialog(
    title: String,
    initial: Int,
    range: IntRange,
    unit: String,
    onDismiss: () -> Unit,
    onConfirm: (Int) -> Unit
) {
    var text by remember(initial) { mutableStateOf(initial.toString()) }
    val parse = { text.toIntOrNull()?.takeIf { it in range } }
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current
    fun submit() {
        parse()?.let {
            keyboard?.hide()
            focusManager.clearFocus()
            onConfirm(it)
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(HubSpacing.gap)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = text,
                        onValueChange = { input ->
                            if (input.length <= 4 && input.all(Char::isDigit)) text = input
                        },
                        singleLine = true,
                        isError = parse() == null,
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Number,
                            imeAction = ImeAction.Done
                        ),
                        keyboardActions = KeyboardActions(onDone = { submit() }),
                        modifier = Modifier.weight(1f).focusRequester(focus)
                    )
                    Text(unit, Modifier.padding(start = HubSpacing.gap), color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Text(
                    "Допустимо: ${range.first}–${range.last}",
                    style = MaterialTheme.typography.bodySmall,
                    color = if (parse() == null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        confirmButton = {
            TextButton(enabled = parse() != null, onClick = { submit() }) { Text("Сохранить") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Отмена") } }
    )
    LaunchedEffect(Unit) {
        focus.requestFocus()
        keyboard?.show()
    }
}

@Composable
internal fun NamesSettingDialog(
    initial: List<String>?,
    onDismiss: () -> Unit,
    onConfirm: (List<String>?) -> Unit
) {
    var text by remember { mutableStateOf(initial.orEmpty().joinToString("\n")) }
    val names = text.lines().map(String::trim).filter(String::isNotEmpty)
    val tooLong = names.firstOrNull { it.length > 60 }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Упражнения") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(HubSpacing.gap)) {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it.take(1200) },
                    label = { Text("По одному названию в строке") },
                    minLines = 3,
                    maxLines = 6,
                    isError = tooLong != null,
                    modifier = Modifier.fillMaxWidth()
                )
                Text(
                    tooLong?.let { "Название длиннее 60 символов: «${it.take(30)}…»" }
                        ?: "Пустое поле — табата без названий.",
                    style = MaterialTheme.typography.bodySmall,
                    color = if (tooLong != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = tooLong == null,
                onClick = { onConfirm(names.ifEmpty { null }) }
            ) { Text("Сохранить") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Отмена") } }
    )
}

@Composable
internal fun TimerInfoLine(label: String, value: String, color: Color = MaterialTheme.colorScheme.onSurfaceVariant) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text("$label: ", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(
            value,
            style = MaterialTheme.typography.bodyMedium,
            color = color,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}
