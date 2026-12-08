package dev.mishakov.pockethub.ui.home

import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import dev.mishakov.pockethub.model.timers.TimerKind
import dev.mishakov.pockethub.model.timers.TimerSession
import dev.mishakov.pockethub.ui.theme.HubCard
import dev.mishakov.pockethub.ui.theme.HubHeader
import dev.mishakov.pockethub.ui.theme.HubIcon
import dev.mishakov.pockethub.ui.theme.HubSpacing
import dev.mishakov.pockethub.ui.theme.OutlineIcon
import dev.mishakov.pockethub.ui.timers.TimerToggleButton
import dev.mishakov.pockethub.ui.timers.formatRemaining
import dev.mishakov.pockethub.ui.timers.phaseColor
import dev.mishakov.pockethub.ui.timers.rememberTimerClock
import dev.mishakov.pockethub.ui.timers.title

@Composable
internal fun HomeScreen(
    activeReminderCount: Int?,
    timersEnabled: Boolean,
    sessions: List<TimerSession>,
    onOpenReminders: () -> Unit,
    onOpenTimers: (TimerKind) -> Unit,
    onToggleTimer: (TimerSession) -> Unit,
    onOpenSettings: () -> Unit
) {
    val activeTimers = if (timersEnabled) sessions.filter { it.isActive } else emptyList()
    val nowElapsed by rememberTimerClock(activeTimers.any { it.isRunning })
    Scaffold { insets ->
        Column(Modifier.fillMaxSize().padding(insets)) {
            HubHeader("PocketHub") {
                IconButton(onClick = onOpenSettings) { OutlineIcon(HubIcon.SETTINGS, "Настройки") }
            }
            Column(
                Modifier.verticalScroll(rememberScrollState()).padding(HubSpacing.page),
                verticalArrangement = Arrangement.spacedBy(HubSpacing.card)
            ) {
                BoxWithConstraints {
                    val reminders: @Composable (Modifier) -> Unit = { modifier ->
                        ModuleTile(
                            "Напоминания", HubIcon.BELL,
                            activeReminderCount?.let { "Активных: $it" } ?: "Расписание и уведомления",
                            modifier, onOpenReminders
                        )
                    }
                    val timers: @Composable (Modifier) -> Unit = { modifier ->
                        ModuleTile(
                            "Таймеры", HubIcon.TIMER,
                            when {
                                !timersEnabled -> "Выключены · настройки"
                                activeTimers.isNotEmpty() -> "Активных: ${activeTimers.size}"
                                else -> "Помодоро и Табата"
                            },
                            modifier,
                            if (timersEnabled) ({ onOpenTimers(TimerKind.POMODORO) }) else onOpenSettings
                        )
                    }
                    if (maxWidth >= 348.dp * LocalDensity.current.fontScale.coerceAtLeast(1f)) {
                        Row(
                            Modifier.height(IntrinsicSize.Min),
                            horizontalArrangement = Arrangement.spacedBy(HubSpacing.gap)
                        ) {
                            reminders(Modifier.weight(1f).fillMaxHeight())
                            timers(Modifier.weight(1f).fillMaxHeight())
                        }
                    } else {
                        Column(verticalArrangement = Arrangement.spacedBy(HubSpacing.gap)) {
                            reminders(Modifier.fillMaxWidth())
                            timers(Modifier.fillMaxWidth())
                        }
                    }
                }
                if (activeTimers.isNotEmpty()) {
                    Text("Активные таймеры", style = MaterialTheme.typography.titleMedium)
                    activeTimers.forEach { session ->
                        ActiveTimerCard(session, nowElapsed, { onOpenTimers(session.kind) }, { onToggleTimer(session) })
                    }
                }
            }
        }
    }
}

@Composable
private fun ModuleTile(title: String, icon: HubIcon, subtitle: String, modifier: Modifier, onClick: () -> Unit) {
    HubCard(modifier) {
        Column(
            Modifier.clickable(onClick = onClick).heightIn(min = 108.dp).padding(HubSpacing.card),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f), CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    OutlineIcon(icon, size = 22.dp, color = MaterialTheme.colorScheme.primary)
                }
                Spacer(Modifier.weight(1f))
                OutlineIcon(HubIcon.CHEVRON, size = 18.dp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Spacer(Modifier.height(6.dp))
            Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 1)
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun ActiveTimerCard(session: TimerSession, nowElapsed: Long, onOpen: () -> Unit, onToggle: () -> Unit) {
    val color = phaseColor(session.phase, session.status)
    HubCard(Modifier.fillMaxWidth()) {
        Column(Modifier.clickable(onClick = onOpen).padding(start = HubSpacing.card, top = 10.dp, bottom = 10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .background(color.copy(alpha = 0.16f), CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    OutlineIcon(
                        dev.mishakov.pockethub.ui.timers.phaseIcon(session.phase, session.status),
                        size = 20.dp,
                        color = color
                    )
                }
                Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
                    Text(session.kind.title, style = MaterialTheme.typography.titleSmall)
                    Text(
                        "${session.phaseTitle()}${if (session.isRunning) "" else " · Пауза"} · ${formatRemaining(session.remainingMs(nowElapsed))}",
                        style = MaterialTheme.typography.bodyMedium,
                        color = color
                    )
                }
                Box(Modifier.padding(end = 4.dp)) {
                    dev.mishakov.pockethub.ui.timers.TimerToggleButton(session, onToggle)
                }
            }
            LinearProgressIndicator(
                progress = { session.progress(nowElapsed) },
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp, end = HubSpacing.card),
                color = color
            )
        }
    }
}
