package dev.mishakov.pockethub.ui.home

import androidx.compose.foundation.Image
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import dev.mishakov.pockethub.R
import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.data.ReminderEntity
import dev.mishakov.pockethub.data.ReminderRepository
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
        series.Editor(rows, bySeries)
        return
    }
    series.DeleteDialog()
    series.ReturnToInboxDialog()
    val activeTimers = remember(sessions, timersEnabled) {
        if (timersEnabled) sessions.filter { it.isActive }.sortedBy { it.kind } else emptyList()
    }
    val clock = rememberTimerClock(activeTimers)
    val frames = rememberProgressFrames(activeTimers.any { it.isRunning })
    var viewportTop by remember { mutableFloatStateOf(0f) }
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
                Modifier.fillMaxWidth().testTag("home-scroll").onGloballyPositioned { viewportTop = it.positionInRoot().y }.verticalScroll(scroll)
                    .padding(horizontal = HubSpacing.page, vertical = HubSpacing.gap),
                verticalArrangement = Arrangement.spacedBy(HubSpacing.gap)
            ) {
                val shoppingTitle = stringResource(R.string.shopping_title)
                val shoppingSubtitle = stringResource(R.string.shopping_subtitle)
                val modules = listOfNotNull(
                    onOpenWorkout?.let { HomeModuleTile("workout", "Дневник тренировок", HubIcon.DUMBBELL, "Новая запись и история", it) },
                    onOpenWallet?.let { HomeModuleTile("wallet", "Кошелёк", HubIcon.WALLET, "Карты со штрихкодами и QR", it) },
                    onOpenShopping?.let { HomeModuleTile("shopping", shoppingTitle, HubIcon.BASKET, shoppingSubtitle, it) }
                )
                CompactTopTiles(
                    timersEnabled = timersEnabled, activeTimerCount = activeTimers.size,
                    onOpenReminders = onOpenReminders, onAdd = { series.edit() },
                    onOpenTimers = if (timersEnabled) ({ onOpenTimers(TimerKind.POMODORO) }) else onOpenSettings,
                    modules = modules
                )
                HomeSyncConflicts()
                reminderState.SaveableStateProvider("home-reminders") {
                    HomeReminders(rows.orEmpty(), occurrenceController, permissionRevision, series, scroll, viewportTop)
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
    SyncConflictEntry(database, rememberSyncCloud(database)) { count, historical, open ->
        val colors = MaterialTheme.colorScheme
        HubCard(Modifier.fillMaxWidth(), bordered = true, borderColor = colors.error.copy(alpha = 0.5f)) {
            Row(
                Modifier.fillMaxWidth().testTag("home-sync-conflicts")
                    .clickable(
                        role = Role.Button,
                        onClickLabel = if (historical > 0) "Подробнее о прежних срабатываниях" else if (count == 1) "Открыть конфликт" else "Открыть конфликты",
                        onClick = open
                    )
                    .heightIn(min = 48.dp).padding(horizontal = 12.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlineIcon(HubIcon.INFO, size = 20.dp, color = colors.error)
                Text(
                    if (historical > 0) "Обмен: прежние срабатывания требуют проверки ($historical)" +
                        (if (count > historical) " · другие конфликты: ${count-historical}" else "") else syncConflictLabel(count), modifier = Modifier.weight(1f),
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

private data class HomeModuleTile(
    val id: String, val title: String,
    val icon: HubIcon, val subtitle: String, val onClick: () -> Unit
)

/** Variant B when titles actually fit; keep separate 48 dp add/navigation targets. */
@Composable
private fun CompactTopTiles(
    timersEnabled: Boolean, activeTimerCount: Int,
    onOpenReminders: () -> Unit, onAdd: () -> Unit, onOpenTimers: () -> Unit,
    modules: List<HomeModuleTile>
) {
    val colors = MaterialTheme.colorScheme
    val status = when {
        !timersEnabled -> "Выключены"
        activeTimerCount > 0 -> "Активных: $activeTimerCount"
        else -> "Помодоро и Табата"
    }
    val brief = when {
        !timersEnabled -> "Выкл."
        activeTimerCount > 0 -> "$activeTimerCount акт."
        else -> "Готовы"
    }
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val half = (maxWidth - 8.dp) / 2
        // Keep both navigation and add as independent touch targets. At the
        // lower end of compact widths use a slightly smaller icon, not smaller
        // text or a touch target that overlaps the label.
        val reminderText = "Напоминания"
        val titleStyle = MaterialTheme.typography.titleSmall
        val reminderTitleWidth = measurer.measure(reminderText, titleStyle, maxLines = 1).size.width
        val iconSize = if (reminderTitleWidth <= with(density) { (half - 48.dp - 6.dp - 24.dp - 4.dp).roundToPx() })
            24.dp else 20.dp
        val reminderLabelWidth = with(density) { (half - 48.dp - 6.dp - iconSize - 4.dp).roundToPx() }
        val timerLabelWidth = with(density) { (half - 12.dp - iconSize - 6.dp - 18.dp - 6.dp).roundToPx() }
        val moduleLabelWidth = with(density) { (half - 12.dp - iconSize - 6.dp - 18.dp - 6.dp).roundToPx() }
        val labelsFit = moduleLabelWidth > 0 && modules.all { module ->
            !measurer.measure(module.title, titleStyle, maxLines = 2,
                constraints = Constraints(maxWidth = moduleLabelWidth)).hasVisualOverflow
        }
        val titlesFit = maxWidth + HubSpacing.page * 2 >= 360.dp &&
            reminderTitleWidth <= reminderLabelWidth &&
            measurer.measure("Таймеры", titleStyle, maxLines = 1).size.width <= timerLabelWidth &&
            measurer.measure(brief, MaterialTheme.typography.bodySmall, maxLines = 1).size.width <= timerLabelWidth &&
            density.fontScale <= 1.3f && labelsFit
        if (titlesFit) {
            Column(Modifier.fillMaxWidth().testTag("home-tiles-b"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    HubCard(Modifier.weight(1f).height(78.dp).testTag("home-reminder-tile"),
                        bordered = true, borderColor = colors.primary.copy(alpha = .65f)) {
                        Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
                            Row(Modifier.weight(1f).fillMaxHeight().clickable(role = Role.Button, onClick = onOpenReminders)
                                .padding(start = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                CompactHomeIcon(HubIcon.BELL, iconSize)
                                Text(reminderText, Modifier.weight(1f).testTag("home-label-reminders"), style = titleStyle, maxLines = 1)
                            }
                            IconButton(onClick = onAdd, modifier = Modifier.testTag("home-add")) {
                                OutlineIcon(HubIcon.ADD, "Добавить напоминание", color = colors.primary)
                            }
                        }
                    }
                    HubCard(Modifier.weight(1f).height(78.dp).testTag("home-timer-tile"),
                        bordered = activeTimerCount > 0, borderColor = colors.primary.copy(alpha = .65f)) {
                        Row(Modifier.fillMaxSize().clickable(role = Role.Button, onClick = onOpenTimers)
                            .semantics { stateDescription = status }.padding(horizontal = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            CompactHomeIcon(HubIcon.TIMER, iconSize)
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text("Таймеры", Modifier.fillMaxWidth().testTag("home-label-timers"), style = titleStyle, maxLines = 1)
                                Text(brief, Modifier.fillMaxWidth().testTag("home-timer-status"), color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall, maxLines = 1)
                            }
                            OutlineIcon(HubIcon.CHEVRON, size = 18.dp, color = colors.onSurfaceVariant)
                        }
                    }
                }
                modules.chunked(2).forEach { pair ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        pair.forEach { module ->
                            CompactModuleTile(module, iconSize, Modifier.weight(1f).height(78.dp))
                        }
                        // An odd enabled-module count leaves the last slot empty, never stretches the tile.
                        if (pair.size == 1) Spacer(Modifier.weight(1f))
                    }
                }
            }
        } else {
            Column(Modifier.fillMaxWidth().testTag("home-tiles-a"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                HubCard(Modifier.fillMaxWidth().testTag("home-reminder-tile"), bordered = true,
                    borderColor = colors.primary.copy(alpha = .65f)) {
                    Row(Modifier.fillMaxWidth().heightIn(min = 58.dp), verticalAlignment = Alignment.CenterVertically) {
                        Row(Modifier.weight(1f).heightIn(min = 58.dp)
                            .clickable(role = Role.Button, onClick = onOpenReminders).padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            HubIconTile(HubIcon.BELL, modifier = Modifier.size(36.dp))
                            Text("Напоминания", Modifier.weight(1f).testTag("home-label-reminders"), style = MaterialTheme.typography.titleSmall)
                        }
                        IconButton(onClick = onAdd, modifier = Modifier.testTag("home-add")) {
                            OutlineIcon(HubIcon.ADD, "Добавить напоминание", color = colors.primary)
                        }
                    }
                }
                HubCard(Modifier.fillMaxWidth().testTag("home-timer-tile"), bordered = activeTimerCount > 0,
                    borderColor = colors.primary.copy(alpha = .65f)) {
                    Row(Modifier.fillMaxWidth().heightIn(min = 58.dp)
                        .clickable(role = Role.Button, onClick = onOpenTimers)
                        .semantics { stateDescription = status }.padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        HubIconTile(HubIcon.TIMER, modifier = Modifier.size(36.dp))
                        Column(Modifier.weight(1f)) {
                            Text("Таймеры", Modifier.fillMaxWidth().testTag("home-label-timers"), style = MaterialTheme.typography.titleSmall)
                            Text(status, Modifier.fillMaxWidth().testTag("home-timer-status"), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                        }
                        OutlineIcon(HubIcon.CHEVRON, size = 18.dp, color = colors.onSurfaceVariant)
                    }
                }
                modules.forEach { ModuleTile(it) }
            }
        }
    }
}

@Composable
private fun CompactHomeIcon(icon: HubIcon, size: Dp) {
    val colors = MaterialTheme.colorScheme
    Box(Modifier.size(size).background(colors.primaryContainer, MaterialTheme.shapes.medium),
        contentAlignment = Alignment.Center) {
        OutlineIcon(icon, size = size - 6.dp, color = colors.onPrimaryContainer)
    }
}

@Composable
private fun CompactModuleTile(module: HomeModuleTile, iconSize: Dp, modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    HubCard(modifier) {
        Row(Modifier.fillMaxSize().testTag("home-module-${module.id}")
            .clickable(role = Role.Button, onClick = module.onClick)
            .semantics { stateDescription = module.subtitle }.padding(horizontal = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            CompactHomeIcon(module.icon, iconSize)
            Text(module.title, Modifier.weight(1f).testTag("home-label-${module.id}"), style = MaterialTheme.typography.titleSmall, maxLines = 2)
            OutlineIcon(HubIcon.CHEVRON, size = 18.dp, color = colors.onSurfaceVariant)
        }
    }
}

@Composable
private fun ModuleTile(module: HomeModuleTile) {
    val colors = MaterialTheme.colorScheme
    HubCard(
        Modifier.fillMaxWidth()
    ) {
        Row(
            Modifier.fillMaxWidth().testTag("home-module-${module.id}").clickable(role = Role.Button, onClick = module.onClick)
                .heightIn(min = 82.dp).padding(HubSpacing.card),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            HubIconTile(module.icon)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(module.title, Modifier.fillMaxWidth().testTag("home-label-${module.id}"), style = MaterialTheme.typography.titleMedium)
                Text(module.subtitle, Modifier.fillMaxWidth(), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            }
            OutlineIcon(HubIcon.CHEVRON, size = 20.dp, color = colors.onSurfaceVariant)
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
