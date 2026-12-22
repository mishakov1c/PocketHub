package dev.mishakov.pockethub.ui.home

import androidx.compose.foundation.Image
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LongState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import dev.mishakov.pockethub.R
import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.data.ReminderEntity
import dev.mishakov.pockethub.data.ReminderRepository
import dev.mishakov.pockethub.data.hasClosedSlot
import dev.mishakov.pockethub.model.timers.TabataConfig
import dev.mishakov.pockethub.model.timers.TimerConfig
import dev.mishakov.pockethub.model.timers.TimerKind
import dev.mishakov.pockethub.model.timers.TimerSession
import dev.mishakov.pockethub.notifications.ReminderOccurrenceController
import dev.mishakov.pockethub.notifications.ReminderScheduler
import dev.mishakov.pockethub.ui.rememberReminderSeriesActions
import dev.mishakov.pockethub.ui.settings.SyncConflictEntry
import dev.mishakov.pockethub.ui.settings.rememberSyncCloud
import dev.mishakov.pockethub.ui.theme.HubCard
import dev.mishakov.pockethub.ui.theme.HubColors
import dev.mishakov.pockethub.ui.theme.HubHeader
import dev.mishakov.pockethub.ui.theme.HubIcon
import dev.mishakov.pockethub.ui.theme.HubIconTile
import dev.mishakov.pockethub.ui.theme.HubSpacing
import dev.mishakov.pockethub.ui.theme.OutlineIcon
import dev.mishakov.pockethub.ui.timers.TimerGlyph
import dev.mishakov.pockethub.ui.timers.TimerToggleButton
import dev.mishakov.pockethub.ui.timers.rememberRemainingText
import dev.mishakov.pockethub.ui.timers.rememberProgressFrames
import dev.mishakov.pockethub.ui.timers.rememberTimerClock
import dev.mishakov.pockethub.ui.timers.timerAccent
import dev.mishakov.pockethub.ui.timers.title

@Composable
internal fun HomeScreen(
    rows: List<ReminderEntity>?,
    repository: ReminderRepository,
    scheduler: ReminderScheduler,
    occurrenceController: ReminderOccurrenceController,
    permissionRevision: Int,
    timersEnabled: Boolean,
    sessions: List<TimerSession>,
    onOpenReminders: () -> Unit,
    onOpenTimers: (TimerKind) -> Unit,
    onOpenWorkout: (() -> Unit)?,
    onOpenWallet: (() -> Unit)?,
    onOpenShopping: (() -> Unit)?,
    onToggleTimer: (TimerSession) -> Unit,
    onOpenSettings: () -> Unit
) {
    val series = rememberReminderSeriesActions(repository, scheduler)
    val scroll = rememberScrollState()
    val reminderState = rememberSaveableStateHolder()
    if (series.editorOpen) {
        val actions = remember(occurrenceController) { occurrenceController.observeCurrent() }
            .collectAsState(initial = null).value ?: return
        val bySeries = actions.groupBy { it.seriesId }
        series.Editor(rows, rows.orEmpty().filter { it.hasClosedSlot(bySeries[it.id].orEmpty()) }.map { it.id }.toSet())
        return
    }
    series.DeleteDialog()
    val activeReminderCount = rows?.count { it.active }
    val activeTimers = remember(sessions, timersEnabled) {
        if (timersEnabled) sessions.filter { it.isActive }.sortedBy { it.kind } else emptyList()
    }
    val clock = rememberTimerClock(activeTimers)
    val frames = rememberProgressFrames(activeTimers.any { it.isRunning })
    Scaffold(snackbarHost = { SnackbarHost(series.snackbar) }) { insets ->
        Column(Modifier.fillMaxSize().padding(insets)) {
            HubHeader("PocketHub", leading = {
                Image(
                    painter = painterResource(R.drawable.pockethub_logo),
                    contentDescription = "Логотип PocketHub",
                    modifier = Modifier.padding(start = 8.dp).size(38.dp)
                )
            }) {
                IconButton(onClick = onOpenSettings) { OutlineIcon(HubIcon.SETTINGS, "Настройки") }
            }
            Column(
                Modifier.fillMaxWidth().verticalScroll(scroll)
                    .padding(horizontal = HubSpacing.page, vertical = HubSpacing.gap),
                verticalArrangement = Arrangement.spacedBy(HubSpacing.gap)
            ) {
                ModuleTile(
                    "Напоминания", HubIcon.BELL,
                    activeReminderCount?.let { "Активных: $it" } ?: "Расписание и уведомления",
                    highlighted = (activeReminderCount ?: 0) > 0,
                    onClick = onOpenReminders,
                    trailing = {
                        IconButton(onClick = { series.edit() }, modifier = Modifier.testTag("home-add")) {
                            OutlineIcon(HubIcon.ADD, "Добавить напоминание", color = MaterialTheme.colorScheme.primary)
                        }
                    }
                )
                ModuleTile(
                    "Таймеры", HubIcon.TIMER,
                    when {
                        !timersEnabled -> "Выключены"
                        activeTimers.isNotEmpty() -> "Активных: ${activeTimers.size}"
                        else -> "Помодоро и Табата"
                    },
                    highlighted = activeTimers.isNotEmpty(),
                    onClick = if (timersEnabled) ({ onOpenTimers(TimerKind.POMODORO) }) else onOpenSettings
                )
                if (onOpenWorkout != null) {
                    ModuleTile(
                        "Дневник тренировок", HubIcon.DUMBBELL, "Новая запись и история",
                        highlighted = false, onClick = onOpenWorkout
                    )
                }
                if (onOpenWallet != null) {
                    ModuleTile(
                        "Кошелёк", HubIcon.WALLET, "Карты со штрихкодами и QR",
                        highlighted = false, onClick = onOpenWallet
                    )
                }
                if (onOpenShopping != null) {
                    ModuleTile(
                        stringResource(R.string.shopping_title), HubIcon.BASKET, stringResource(R.string.shopping_subtitle),
                        highlighted = false, onClick = onOpenShopping
                    )
                }
                HomeSyncConflicts()
                reminderState.SaveableStateProvider("home-reminders") {
                    HomeReminders(rows.orEmpty(), occurrenceController, permissionRevision, series)
                }
                if (activeTimers.isNotEmpty()) {
                    Text(
                        "Активные таймеры",
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.padding(top = 7.dp, bottom = 2.dp)
                    )
                    activeTimers.forEach { session ->
                        ActiveTimerCard(session, clock, frames, { onOpenTimers(session.kind) }, { onToggleTimer(session) })
                    }
                }
            }
        }
    }
}

@Composable
private fun HomeSyncConflicts() {
    val context = LocalContext.current
    val database = remember(context) { ReminderDatabase.getInstance(context) }
    SyncConflictEntry(database, rememberSyncCloud(database)) { count, open ->
        val colors = MaterialTheme.colorScheme
        HubCard(Modifier.fillMaxWidth(), bordered = true, borderColor = colors.error.copy(alpha = 0.5f)) {
            Row(
                Modifier.fillMaxWidth().testTag("home-sync-conflicts")
                    .clickable(
                        role = Role.Button,
                        onClickLabel = if (count == 1) "Открыть конфликт" else "Открыть конфликты",
                        onClick = open
                    )
                    .heightIn(min = 48.dp).padding(horizontal = 12.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlineIcon(HubIcon.INFO, size = 20.dp, color = colors.error)
                Text(
                    syncConflictLabel(count), modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.titleSmall
                )
                OutlineIcon(HubIcon.CHEVRON, size = 18.dp, color = colors.onSurfaceVariant)
            }
        }
    }
}

internal fun syncConflictLabel(count: Int, compact: Boolean = false): String {
    val noun = when {
        count % 100 in 11..14 -> "конфликтов"
        count % 10 == 1 -> "конфликт"
        count % 10 in 2..4 -> "конфликта"
        else -> "конфликтов"
    }
    return if (compact) "$count $noun" else "$count $noun синхронизации"
}

@Composable
private fun ModuleTile(
    title: String,
    icon: HubIcon,
    subtitle: String,
    highlighted: Boolean,
    onClick: () -> Unit,
    trailing: (@Composable () -> Unit)? = null
) {
    val colors = MaterialTheme.colorScheme
    HubCard(
        Modifier.fillMaxWidth(), bordered = highlighted,
        borderColor = colors.primary.copy(alpha = 0.65f)
    ) {
        Row(
            Modifier.clickable(onClick = onClick).heightIn(min = 82.dp).padding(HubSpacing.card),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            HubIconTile(icon)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            }
            if (trailing != null) trailing()
            else OutlineIcon(HubIcon.CHEVRON, size = 20.dp, color = colors.onSurfaceVariant)
        }
    }
}

@Composable
private fun ActiveTimerCard(
    snapshot: TimerSession,
    clock: LongState,
    frames: LongState,
    onOpen: () -> Unit,
    onToggle: () -> Unit
) {
    val session by remember(snapshot, clock) { derivedStateOf { snapshot.atTime(clock.longValue) } }
    if (!session.isActive) return
    val time = rememberRemainingText(session, clock)
    val color = if (session.kind == TimerKind.POMODORO) HubColors.tomato else timerAccent(session.kind)
    val colors = MaterialTheme.colorScheme
    val tabata = (session.config as? TimerConfig.Tabata)?.values
    HubCard(Modifier.fillMaxWidth(), bordered = true) {
        Column(
            Modifier.clickable(onClick = onOpen).padding(horizontal = HubSpacing.card, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(7.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Box(
                    Modifier.size(46.dp).background(color.copy(alpha = 0.12f), MaterialTheme.shapes.medium)
                        .testTag("home-${session.kind.id}-icon"),
                    contentAlignment = Alignment.Center
                ) {
                    OutlineIcon(
                        if (session.kind == TimerKind.POMODORO) HubIcon.POMODORO else HubIcon.TABATA,
                        if (session.kind == TimerKind.POMODORO) "Иконка Помодоро" else "Иконка Табаты",
                        size = 26.dp,
                        color = color
                    )
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(session.kind.title, style = MaterialTheme.typography.titleSmall)
                    Text(
                        "${if (session.isRunning) session.phaseTitle() else "Пауза"} · $time",
                        style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
                        color = colors.onSurfaceVariant
                    )
                    if (tabata != null) {
                        Text(roundAndCycle(session, tabata), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                    }
                }
                TimerToggleButton(session, onToggle)
            }
            Canvas(Modifier.fillMaxWidth().height(6.dp)) {
                val radius = CornerRadius(size.height / 2f)
                drawRoundRect(color.copy(alpha = 0.25f), cornerRadius = radius)
                val width = size.width * session.progress(maxOf(clock.longValue, frames.longValue))
                if (width > 0f) drawRoundRect(color, size = Size(width, size.height), cornerRadius = radius)
            }
        }
    }
}

private fun roundAndCycle(session: TimerSession, values: TabataConfig): String =
    "Раунд ${session.round}/${values.rounds} · Цикл ${session.cycle}/${values.cycles}"
