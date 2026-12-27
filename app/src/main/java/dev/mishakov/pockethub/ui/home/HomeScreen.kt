package dev.mishakov.pockethub.ui.home

import androidx.compose.foundation.Image
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.material3.Surface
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
import androidx.compose.ui.graphics.Color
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
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.res.painterResource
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
                // The rest of this home dashboard is Russian; keep its tile labels consistent.
                val shoppingTitle = "Списки"
                val shoppingSubtitle = "Личные списки"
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

private val compactTileHeight = 66.dp
private val compactTilePadding = 3.dp
private val compactTileHorizontalPadding = 6.dp
private val compactIconGap = 2.dp
private val compactTimerStatusGap = 1.dp
private val compactAddTarget = 48.dp

/** Compact centered stacks when both width and height really fit. */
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
        val reminderText = "Напоминания"
        val titleStyle = MaterialTheme.typography.titleSmall
        val statusStyle = MaterialTheme.typography.bodySmall
        val labelWidth = with(density) { (half - compactTileHorizontalPadding * 2).roundToPx() }
        val reminderLabelWidth = with(density) { (half - compactAddTarget - compactTileHorizontalPadding * 2).roundToPx() }
        val labels = if (labelWidth > 0 && reminderLabelWidth > 0) {
            val limits = Constraints(maxWidth = labelWidth)
            listOf(
                measurer.measure(reminderText, titleStyle, maxLines = 1,
                    constraints = Constraints(maxWidth = reminderLabelWidth)),
                measurer.measure("Таймеры", titleStyle, maxLines = 1, constraints = limits),
                measurer.measure(brief, statusStyle, maxLines = 1, constraints = limits)
            ) + modules.map { measurer.measure(it.title, titleStyle, maxLines = 2, constraints = limits) }
        } else emptyList()
        // Use the same geometry as the actual stacks. Smaller icons are allowed,
        // but never shrink fonts or the add target to force the two-column grid.
        val iconSize = listOf(20.dp, 18.dp).firstOrNull { icon ->
            if (labels.isEmpty() || labels.any { it.hasVisualOverflow }) false
            else {
                val available = with(density) {
                    compactTileHeight.roundToPx() - 2 * compactTilePadding.roundToPx() -
                        icon.roundToPx() - compactIconGap.roundToPx()
                }
                val timerHeight = labels[1].size.height + labels[2].size.height +
                    with(density) { compactTimerStatusGap.roundToPx() }
                labels[0].size.height <= available && timerHeight <= available &&
                    labels.drop(3).all { it.size.height <= available }
            }
        }
        val titlesFit = maxWidth + HubSpacing.page * 2 >= 360.dp &&
            density.fontScale <= 1.3f && iconSize != null
        if (titlesFit && iconSize != null) {
            Column(Modifier.fillMaxWidth().testTag("home-tiles-b"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    HomeTileCard(Modifier.weight(1f).height(compactTileHeight).testTag("home-reminder-tile"),
                        bordered = true, borderColor = colors.primary.copy(alpha = .65f)) {
                        Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.Top) {
                            // The add target is a separate 48 dp sibling. Use the nearest
                            // safe position to the full card center, without overlapping it.
                            BoxWithConstraints(Modifier.weight(1f).fillMaxHeight()
                                .testTag("home-reminder-body")
                                .clickable(role = Role.Button, onClick = onOpenReminders)) {
                                val titleDp = with(density) { labels[0].size.width.toDp() } + 2.dp
                                val contentWidth = minOf(maxWidth - compactTileHorizontalPadding * 2, maxOf(titleDp, iconSize))
                                val center = minOf((maxWidth + compactAddTarget) / 2,
                                    maxWidth - compactTileHorizontalPadding - contentWidth / 2)
                                CompactCenteredStack(HubIcon.BELL, "reminders", reminderText, iconSize,
                                    Modifier.offset(x = (center - contentWidth / 2).coerceAtLeast(0.dp))
                                        .width(contentWidth).fillMaxHeight(), maxLines = 1)
                            }
                            IconButton(onClick = onAdd, modifier = Modifier.width(compactAddTarget)
                                .fillMaxHeight().testTag("home-add")) {
                                OutlineIcon(HubIcon.ADD, "Добавить напоминание", color = colors.primary, size = 20.dp)
                            }
                        }
                    }
                    HomeTileCard(Modifier.weight(1f).height(compactTileHeight).testTag("home-timer-tile"),
                        bordered = activeTimerCount > 0, borderColor = colors.primary.copy(alpha = .65f)) {
                        CompactCenteredStack(HubIcon.TIMER, "timers", "Таймеры", iconSize,
                            Modifier.fillMaxSize().clickable(role = Role.Button, onClick = onOpenTimers)
                                .semantics { stateDescription = status }
                                .padding(horizontal = compactTileHorizontalPadding),
                            maxLines = 1, subtitle = brief)
                    }
                }
                modules.chunked(2).forEach { pair ->
                    if (pair.size == 1) {
                        // Center the last half-width tile instead of filling the empty slot.
                        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                            CompactModuleTile(pair.single(), iconSize, Modifier.width(half).height(compactTileHeight))
                        }
                    } else {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            pair.forEach { module ->
                                CompactModuleTile(module, iconSize, Modifier.weight(1f).height(compactTileHeight))
                            }
                        }
                    }
                }
            }
        } else {
            Column(Modifier.fillMaxWidth().testTag("home-tiles-a"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                HomeTileCard(Modifier.fillMaxWidth().testTag("home-reminder-tile"), bordered = true,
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
                HomeTileCard(Modifier.fillMaxWidth().testTag("home-timer-tile"), bordered = activeTimerCount > 0,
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
private fun CompactHomeIcon(icon: HubIcon, size: Dp, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    Box(modifier.size(size).background(colors.primaryContainer, MaterialTheme.shapes.medium),
        contentAlignment = Alignment.Center) {
        OutlineIcon(icon, size = size - 4.dp, color = colors.onPrimaryContainer)
    }
}

@Composable
private fun HomeTileCard(
    modifier: Modifier = Modifier, bordered: Boolean = false,
    borderColor: Color = MaterialTheme.colorScheme.outlineVariant, content: @Composable () -> Unit
) {
    Surface(modifier = modifier, shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surface,
        border = if (bordered) BorderStroke(1.dp, borderColor) else null, content = content)
}

/** Same icon and title bands on every compact tile, even when a status adds a third line. */
@Composable
private fun CompactCenteredStack(
    icon: HubIcon, id: String, title: String, iconSize: Dp, modifier: Modifier,
    maxLines: Int = 2, subtitle: String? = null
) {
    Column(modifier.padding(vertical = compactTilePadding),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Top) {
        CompactHomeIcon(icon, iconSize, Modifier.testTag("home-icon-$id"))
        Spacer(Modifier.height(compactIconGap))
        Text(title, Modifier.fillMaxWidth().testTag("home-label-$id"),
            style = MaterialTheme.typography.titleSmall, maxLines = maxLines, textAlign = TextAlign.Center)
        if (subtitle != null) {
            Spacer(Modifier.height(compactTimerStatusGap))
            Text(subtitle, Modifier.fillMaxWidth().testTag("home-timer-status"),
                color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall,
                maxLines = 1, textAlign = TextAlign.Center)
        }
    }
}

@Composable
private fun CompactModuleTile(module: HomeModuleTile, iconSize: Dp, modifier: Modifier) {
    HomeTileCard(modifier) {
        CompactCenteredStack(module.icon, module.id, module.title, iconSize,
            Modifier.fillMaxSize().testTag("home-module-${module.id}")
                .clickable(role = Role.Button, onClick = module.onClick)
                .semantics { stateDescription = module.subtitle }
                .padding(horizontal = compactTileHorizontalPadding))
    }
}

@Composable
private fun ModuleTile(module: HomeModuleTile) {
    val colors = MaterialTheme.colorScheme
    HomeTileCard(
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
