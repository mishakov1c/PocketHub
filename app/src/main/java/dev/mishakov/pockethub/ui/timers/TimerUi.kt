package dev.mishakov.pockethub.ui.timers

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.os.SystemClock
import android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
import androidx.compose.animation.core.withInfiniteAnimationFrameNanos
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.LongState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.mishakov.pockethub.R
import dev.mishakov.pockethub.model.timers.TimerKind
import dev.mishakov.pockethub.model.timers.TimerSession
import dev.mishakov.pockethub.model.timers.TimerStatus
import dev.mishakov.pockethub.timers.TimerService
import dev.mishakov.pockethub.ui.theme.HubActionButton
import dev.mishakov.pockethub.ui.theme.HubCard
import dev.mishakov.pockethub.ui.theme.HubColors
import dev.mishakov.pockethub.ui.theme.HubIcon
import dev.mishakov.pockethub.ui.theme.HubPreferenceRow
import dev.mishakov.pockethub.ui.theme.HubSpacing
import dev.mishakov.pockethub.ui.theme.LocalHubDark
import dev.mishakov.pockethub.ui.theme.OutlineIcon
import kotlinx.coroutines.delay

internal val TimerKind.title: String
    get() = when (this) {
        TimerKind.POMODORO -> "Помодоро"
        TimerKind.TABATA -> "Табата"
    }

internal fun formatSeconds(seconds: Long): String =
    (seconds / 60).toString().padStart(2, '0') + ":" + (seconds % 60).toString().padStart(2, '0')

/** Wake the text at the next displayed second or phase boundary. */
@Composable
internal fun rememberTimerClock(sessions: List<TimerSession>): LongState {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val running = remember(sessions) { sessions.filter(TimerSession::isRunning) }
    val clock = remember(running) { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(lifecycle, running) {
        if (running.isNotEmpty()) lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                val now = SystemClock.elapsedRealtime()
                clock.longValue = now
                val tillDisplayChange = running.mapNotNull { snapshot ->
                    val session = snapshot.atTime(now)
                    if (session.isRunning) (session.remainingMs(now) - 1L) % 1_000L + 1L else null
                }.minOrNull() ?: break
                delay(tillDisplayChange)
            }
        }
    }
    return clock
}

/** Read in the draw pass so ticking the arc never recomposes its text or settings. */
@Composable
internal fun rememberProgressFrames(running: Boolean): LongState {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val frame = remember { mutableLongStateOf(0L) }
    LaunchedEffect(lifecycle, running) {
        if (running) lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) withInfiniteAnimationFrameNanos { frame.longValue = SystemClock.elapsedRealtime() }
        }
    }
    return frame
}

@Composable
internal fun rememberRemainingText(session: TimerSession?, clock: LongState, idleMs: Long = 0L): String {
    val seconds by remember(session, clock, idleMs) {
        derivedStateOf { ((session?.remainingMs(clock.longValue) ?: idleMs) + 999L) / 1_000L }
    }
    return remember(seconds) { formatSeconds(seconds) }
}

internal fun toggleTimer(context: Context, session: TimerSession) {
    when (session.status) {
        TimerStatus.RUNNING -> TimerService.pause(context, session.kind)
        TimerStatus.PAUSED -> TimerService.resume(context, session.kind)
        TimerStatus.FINISHED -> Unit
    }
}

/**
 * Holds FLAG_KEEP_SCREEN_ON on the visible window while [active] is true. The flag is
 * cleared on pause/finish/reset (caller stops passing true), on leaving this screen
 * (disposal) and when the app goes to the background. No wakelock is used.
 */
@Composable
internal fun KeepScreenOn(active: Boolean) {
    val context = LocalContext.current
    val window = remember(context) {
        generateSequence(context) { (it as? ContextWrapper)?.baseContext }
            .filterIsInstance<Activity>().firstOrNull()?.window
    } ?: return
    val owner = LocalLifecycleOwner.current
    DisposableEffect(window, owner, active) {
        if (!active) return@DisposableEffect onDispose {}
        val observer = LifecycleEventObserver { _, _ ->
            if (owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                window.addFlags(FLAG_KEEP_SCREEN_ON)
            } else {
                window.clearFlags(FLAG_KEEP_SCREEN_ON)
            }
        }
        owner.lifecycle.addObserver(observer)
        onDispose {
            owner.lifecycle.removeObserver(observer)
            window.clearFlags(FLAG_KEEP_SCREEN_ON)
        }
    }
}

@Composable
internal fun timerAccent(kind: TimerKind): Color =
    if (kind == TimerKind.POMODORO) MaterialTheme.colorScheme.primary
    else if (LocalHubDark.current) HubColors.purple
    else MaterialTheme.colorScheme.secondary

/** Brand artwork from `assets/icons`; prepared as transparent WebP with equal optical weight. */
@Composable
internal fun TimerGlyph(kind: TimerKind, size: Dp, modifier: Modifier = Modifier) {
    Image(
        painter = painterResource(if (kind == TimerKind.POMODORO) R.drawable.timer_pomodoro else R.drawable.timer_tabata),
        contentDescription = null,
        contentScale = ContentScale.Fit,
        modifier = modifier
            .size(width = if (kind == TimerKind.TABATA) size * 1.55f else size, height = size)
            .testTag("timer-glyph-${kind.id}")
    )
}

@Composable
internal fun TimerRing(
    kind: TimerKind,
    session: TimerSession?,
    clock: LongState,
    idleRemainingMs: Long,
    idleTitle: String,
    detail: String,
    intervalDots: Int = 0,
    completedDots: Int = 0,
    exercise: String? = null,
    nextExercise: Boolean = false,
    wide: Boolean = false
) {
    val status = session?.status
    val color = timerAccent(kind)
    val frames = rememberProgressFrames(session?.isRunning == true)
    val labelColor = if (kind == TimerKind.TABATA) MaterialTheme.colorScheme.secondary else color
    val highlight = if (kind == TimerKind.TABATA) Color(0xFFBB90FF) else Color(0xFF7DBBFF)
    val time = rememberRemainingText(session, clock, idleRemainingMs)
    val title = when (status) {
        TimerStatus.PAUSED -> if (exercise == null) "Пауза" else "Пауза · ${session.phaseTitle()}"
        TimerStatus.FINISHED -> "Завершено"
        else -> session?.phaseTitle() ?: idleTitle
    }

    BoxWithConstraints(Modifier.fillMaxWidth().testTag("timer-ring"), contentAlignment = Alignment.Center) {
        val diameter = minOf(maxWidth, maxHeight, if (wide) 540.dp else 460.dp)
        if (diameter <= 0.dp) return@BoxWithConstraints
        val density = LocalDensity.current
        val d = diameter.value
        val horizontalPadding = diameter * if (exercise == null) 0.09f else 0.075f
        fun fitFont(nominal: Float, limit: Float) = with(density) {
            minOf(nominal, limit.dp.toSp().value).sp
        }
        val timeSize = when {
            exercise != null -> fitFont(88f, d * 0.19f)
            wide -> fitFont(120f, minOf(d * 0.33f, d * 1.43f / time.length))
            else -> fitFont(100f, minOf(d * 0.23f, d * 1.43f / time.length))
        }
        val phaseSize = fitFont(if (wide) 32f else (d * 0.057f).coerceAtLeast(18f), d * 0.087f)
        val detailSize = fitFont(if (wide) 24f else (d * 0.044f).coerceAtLeast(14f), d * 0.068f)
        Box(Modifier.size(diameter), contentAlignment = Alignment.Center) {
            Canvas(Modifier.matchParentSize()) {
                val strokeWidth = minOf(13.dp, diameter * 0.065f).toPx()
                val inset = strokeWidth / 2f
                val arcSize = Size(size.width - strokeWidth, size.height - strokeWidth)
                val radius = (size.minDimension - strokeWidth) / 2f
                val progress = session?.progress(maxOf(clock.longValue, frames.longValue)) ?: 0f
                drawCircle(color.copy(alpha = 0.27f), radius, style = Stroke(strokeWidth))
                if (progress > 0f) {
                    rotate(-90f) {
                        drawArc(
                            brush = Brush.sweepGradient(0f to highlight, 0.55f to color, 1f to color, center = center),
                            startAngle = 0f,
                            sweepAngle = 360f * progress,
                            useCenter = false,
                            topLeft = Offset(inset, inset),
                            size = arcSize,
                            style = Stroke(strokeWidth, cap = StrokeCap.Round)
                        )
                    }
                } else {
                    drawCircle(highlight, inset, Offset(center.x, inset))
                }
            }
            Column(
                modifier = Modifier.padding(horizontal = horizontalPadding),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                TimerGlyph(kind, diameter * (if (exercise == null) 0.15f else 0.10f))
                Text(
                    title,
                    modifier = Modifier.testTag("timer-ring-phase"),
                    style = MaterialTheme.typography.titleMedium,
                    fontSize = phaseSize,
                    lineHeight = phaseSize * 1.12f,
                    color = labelColor,
                    maxLines = if (exercise == null) 1 else 2,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center
                )
                if (exercise != null) {
                    if (nextExercise) {
                        Text(
                            "Далее",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    val nameSize = fitFont(42f, d * 0.092f)
                    BasicText(
                        exercise,
                        modifier = Modifier.testTag("tabata-ring-exercise"),
                        style = MaterialTheme.typography.headlineSmall.copy(
                            color = MaterialTheme.colorScheme.onBackground,
                            fontSize = nameSize,
                            lineHeight = nameSize * 1.12f,
                            fontWeight = FontWeight.SemiBold,
                            textAlign = TextAlign.Center
                        ),
                        maxLines = 3,
                        autoSize = TextAutoSize.StepBased(
                            minFontSize = (nameSize.value * 0.45f).sp,
                            maxFontSize = nameSize,
                            stepSize = 1.sp
                        )
                    )
                }
                Text(
                    time,
                    fontSize = timeSize,
                    lineHeight = timeSize * 1.05f,
                    fontWeight = FontWeight.SemiBold,
                    style = MaterialTheme.typography.displayLarge.copy(fontFeatureSettings = "tnum", letterSpacing = 0.sp),
                    maxLines = 1,
                    softWrap = false,
                    color = MaterialTheme.colorScheme.onBackground,
                    modifier = Modifier.semantics { contentDescription = "Осталось $time" }
                )
                Text(
                    detail,
                    style = MaterialTheme.typography.bodyMedium,
                    fontSize = detailSize,
                    lineHeight = detailSize * 1.15f,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                if (intervalDots > 0) {
                    val dotStep = minOf(13.dp, diameter * 0.65f / intervalDots)
                    Row(
                        Modifier.padding(top = 4.dp).semantics {
                            contentDescription = "Выполнено интервалов: $completedDots из $intervalDots"
                        },
                        horizontalArrangement = Arrangement.spacedBy(dotStep * 0.46f)
                    ) {
                        repeat(intervalDots) { index ->
                            Box(
                                Modifier.size(dotStep * 0.54f).background(
                                    if (index < completedDots) labelColor else color.copy(alpha = 0.29f),
                                    CircleShape
                                )
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun TimerToggleButton(session: TimerSession, onToggle: () -> Unit) {
    val color = timerAccent(session.kind)
    val playing = session.isRunning
    IconButton(
        onClick = onToggle,
        colors = IconButtonDefaults.iconButtonColors(contentColor = MaterialTheme.colorScheme.onSurface)
    ) {
        Box(
            Modifier.size(42.dp).background(color.copy(alpha = 0.28f), CircleShape),
            contentAlignment = Alignment.Center
        ) {
            OutlineIcon(
                if (playing) HubIcon.PAUSE else HubIcon.PLAY,
                "${if (playing) "Пауза" else "Продолжить"}: ${session.kind.title}",
                size = 22.dp
            )
        }
    }
}

@Composable
internal fun TimerControls(
    kind: TimerKind,
    session: TimerSession?,
    onStart: () -> Unit,
    onToggle: () -> Unit,
    onReset: () -> Unit
) {
    val active = session?.isActive == true
    val running = session?.isRunning == true
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (active) {
            IconButton(onClick = onReset) {
                Box(
                    Modifier.size(46.dp).background(MaterialTheme.colorScheme.surface, MaterialTheme.shapes.medium),
                    contentAlignment = Alignment.Center
                ) {
                    OutlineIcon(HubIcon.RESET, "Сброс")
                }
            }
            Spacer(Modifier.width(14.dp))
        }
        HubActionButton(
            label = when {
                running -> "Пауза"
                active -> "Продолжить"
                else -> "Старт"
            },
            onClick = if (active) onToggle else onStart,
            leading = if (running) HubIcon.PAUSE else HubIcon.PLAY,
            color = if (kind == TimerKind.TABATA) Color(0xFF7743CD) else HubColors.action,
            modifier = Modifier.widthIn(min = 140.dp)
        )
        if (active) Spacer(Modifier.width(62.dp))
    }
}

@Composable
internal fun TimerSettingsCard(content: @Composable () -> Unit) {
    HubCard(Modifier.fillMaxWidth()) { Column { content() } }
}

@Composable
internal fun TimerSettingRow(
    icon: HubIcon,
    title: String,
    value: String,
    onClick: () -> Unit,
    enabled: Boolean = true,
    subtitle: String? = null
) {
    HubPreferenceRow(icon, title, value, onClick, Modifier.testTag("setting-$title"), enabled, subtitle)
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
