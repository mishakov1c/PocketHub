package dev.mishakov.pockethub.ui.home

import android.content.Context
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.clickable
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.zIndex
import kotlin.math.roundToInt
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.mishakov.pockethub.data.*
import dev.mishakov.pockethub.model.OccurrenceState
import dev.mishakov.pockethub.model.ReminderDates
import dev.mishakov.pockethub.model.RepeatRule
import dev.mishakov.pockethub.notifications.ReminderOccurrenceController
import dev.mishakov.pockethub.ui.AgendaCommand
import dev.mishakov.pockethub.ui.ReminderOccurrenceDialogs
import dev.mishakov.pockethub.ui.ReminderOccurrenceDetails
import dev.mishakov.pockethub.ui.ReminderSeriesActions
import dev.mishakov.pockethub.ui.ReminderTimeLine
import dev.mishakov.pockethub.ui.rememberReminderTime
import dev.mishakov.pockethub.ui.repeatLabel
import dev.mishakov.pockethub.ui.scheduleSummary
import dev.mishakov.pockethub.ui.theme.HubCard
import dev.mishakov.pockethub.ui.theme.HubIcon
import dev.mishakov.pockethub.ui.theme.LocalHubDark
import dev.mishakov.pockethub.ui.theme.OutlineIcon
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.DayOfWeek
import java.time.temporal.TemporalAdjusters
import java.util.Locale
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

internal data class HomeSlot(
    val item: ReminderEntity,
    val slot: LocalDateTime,
    val time: LocalDateTime,
    val exception: ReminderOccurrenceEntity? = null
) {
    val slots get() = listOf(ReminderDates.formatStorage(slot))
    val expected get() = ReminderDates.formatStorage(time)
    // PC and MP share the wall-clock deadline for calendar attention.
    // The notification scheduler retains its own DST-aware alarm conversion.
    fun isDue(now: ZonedDateTime) = time <= now.toLocalDateTime()

    fun target() = OccurrenceTarget(item.id, slots, expected, item.title, item, exception)
    fun label(isToday: Boolean): String =
        time.format(DateTimeFormatter.ofPattern(if (isToday) "HH:mm" else "dd.MM.yyyy · HH:mm"))

}

internal fun HomeSlot.overdueColor(now: ZonedDateTime, dark: Boolean): Color? = when {
    !isDue(now) -> null
    dark -> Color(0xFFFF7580)
    else -> Color(0xFFB32737)
}

internal data class HomeAgenda(val today: List<HomeSlot>)

private val agendaOrder = compareBy<HomeSlot>({ it.time }, { it.item.id }, { it.slot })

private fun openAgenda(
    rows: List<ReminderEntity>, actions: Map<String, List<ReminderOccurrenceEntity>>,
    now: ZonedDateTime, day: LocalDate, carry: Boolean
): List<HomeSlot> = rows.flatMap { item ->
    val exceptions = actions[item.id].orEmpty()
    val byId = exceptions.associateBy { it.id }
    item.openForDay(now, exceptions, day, carry).map {
        HomeSlot(item, it.originalSlot, it.effectiveLocal, byId[it.occurrenceId])
    }
}.sortedWith(agendaOrder)

internal fun homeAgenda(rows: List<ReminderEntity>, actions: List<ReminderOccurrenceEntity>, now: ZonedDateTime): HomeAgenda =
    HomeAgenda(openAgenda(rows, actions.groupBy { it.seriesId }, now, now.toLocalDate(), carry = true))

internal fun weekMonday(day: LocalDate): LocalDate =
    day.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))

internal data class WeekDay(val date: LocalDate, val slots: List<HomeSlot>)
internal data class WeekAgenda(val monday: LocalDate, val overdue: List<HomeSlot>, val days: List<WeekDay>)

internal fun weekAgenda(
    rows: List<ReminderEntity>, actions: List<ReminderOccurrenceEntity>, now: ZonedDateTime, requested: LocalDate
): WeekAgenda {
    val current = weekMonday(now.toLocalDate())
    val monday = maxOf(current, weekMonday(requested))
    val bySeries = actions.groupBy { it.seriesId }
    val today = if (monday == current) openAgenda(rows, bySeries, now, now.toLocalDate(), carry = true) else emptyList()
    return assembleWeek(monday, current, today, calendarDays(rows, bySeries, now, monday), now)
}

private fun calendarDays(
    rows: List<ReminderEntity>, bySeries: Map<String, List<ReminderOccurrenceEntity>>, now: ZonedDateTime, monday: LocalDate
): List<WeekDay> = (0L..6L).map { offset ->
    val date = monday.plusDays(offset)
    WeekDay(date, openAgenda(rows, bySeries, now, date, carry = false))
}

private fun assembleWeek(
    monday: LocalDate, current: LocalDate, today: List<HomeSlot>, days: List<WeekDay>, now: ZonedDateTime
): WeekAgenda {
    val overdue = if (monday == current) today.filter { it.isDue(now) } else emptyList()
    val overdueIds = overdue.mapTo(hashSetOf()) { it.item.id to it.slot }
    return WeekAgenda(monday, overdue, days.map { it.copy(slots = it.slots.filterNot { row ->
        (row.item.id to row.slot) in overdueIds
    }) })
}

private val russian = Locale.forLanguageTag("ru-RU")
internal fun weekRange(monday: LocalDate, compact: Boolean = false): String {
    val sunday = monday.plusDays(6)
    if (compact) return if (monday.year == sunday.year && monday.month == sunday.month)
        "${monday.dayOfMonth}–${sunday.format(DateTimeFormatter.ofPattern("dd.MM.yyyy"))}"
    else if (monday.year == sunday.year)
        "${monday.format(DateTimeFormatter.ofPattern("dd.MM"))}–${sunday.format(DateTimeFormatter.ofPattern("dd.MM.yyyy"))}"
    else "${monday.format(DateTimeFormatter.ofPattern("dd.MM.yy"))}–${sunday.format(DateTimeFormatter.ofPattern("dd.MM.yy"))}"
    val full = DateTimeFormatter.ofPattern("d MMMM yyyy", russian)
    return when {
        monday.year != sunday.year -> "${monday.format(full)} – ${sunday.format(full)}"
        monday.month != sunday.month -> "${monday.format(DateTimeFormatter.ofPattern("d MMMM", russian))} – ${sunday.format(full)}"
        else -> "${monday.dayOfMonth}–${sunday.format(full)}"
    }
}

@Composable
internal fun HomeReminders(
    rows: List<ReminderEntity>,
    controller: ReminderOccurrenceController,
    revision: Int,
    series: ReminderSeriesActions,
    scroll: ScrollState,
    viewportTop: Float
) {
    val context = LocalContext.current
    // Query actual today regardless of the selected week; future exceptions and
    // open carry-over rows remain available in this read-only projection.
    val day = rememberReminderTime(revision).toLocalDate()
    val flow = remember(controller, day) { controller.observeCurrent(day) }
    val actions = flow.collectAsState(initial = null).value ?: return
    val now = rememberReminderTime(revision, rows, actions)
    val agenda = remember(rows, actions, now.toLocalDate(), now.zone) { homeAgenda(rows, actions, now) }
    val prefs = remember(context) { context.getSharedPreferences("home_reminders", Context.MODE_PRIVATE) }
    // Do not reuse the old "stars" setting as Week. On upgrade it falls back to Today.
    var week by key("home-agenda-view-v2") { rememberSaveable { mutableStateOf(prefs.getString("agenda_view", "today") == "week") } }
    // Keep the real tabs in the one scroll container: the anchor retains its
    // normal space, while the tabs alone translate to the viewport top.
    // No duplicate controls, nested scrolling, or independent scroll offsets.
    var anchorRoot by remember { mutableFloatStateOf(Float.NaN) }
    Column(Modifier.fillMaxWidth().testTag("home-reminders").zIndex(1f)
        .background(MaterialTheme.colorScheme.surface, RoundedCornerShape(12.dp))) {
        Box(Modifier.fillMaxWidth().zIndex(1f).onGloballyPositioned {
            anchorRoot = it.positionInRoot().y + scroll.value
        }) {
            Column(Modifier.fillMaxWidth().offset {
                IntOffset(0, if (anchorRoot.isNaN()) 0
                    else (viewportTop + scroll.value - anchorRoot).coerceAtLeast(0f).roundToInt())
            }.background(MaterialTheme.colorScheme.surface, RoundedCornerShape(12.dp))
                .testTag("home-pinned-tabs").padding(horizontal = 12.dp, vertical = 6.dp)) {
                AgendaTabs(agenda.today.size, week) { selected ->
                    week = selected
                    prefs.edit().putString("agenda_view", if (week) "week" else "today").apply()
                }
            }
        }
        Column(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 6.dp)) {
            ReminderAgenda(rows, actions, now, week, controller, series, agenda.today, prefs)
        }
    }
}

@Composable
internal fun AgendaTabs(todayCount: Int, week: Boolean, onSelect: (Boolean) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val selectedBackground = if (LocalHubDark.current) lerp(colors.primaryContainer, colors.primary, .20f)
        else colors.primaryContainer
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf("Сегодня · $todayCount", "Неделя").forEachIndexed { index, label ->
            FilterChip(selected = week == (index == 1), onClick = { onSelect(index == 1) },
                label = { Text(label) }, modifier = Modifier.weight(1f).testTag("home-tab-$index"),
                colors = FilterChipDefaults.filterChipColors(selectedContainerColor = selectedBackground,
                    selectedLabelColor = colors.onPrimaryContainer))
        }
    }
}

/** Shared occurrence rows, menus and day navigation. Parent owns vertical scrolling. */
@Composable
internal fun ReminderAgenda(
    rows: List<ReminderEntity>, actions: List<ReminderOccurrenceEntity>, now: ZonedDateTime,
    week: Boolean, controller: ReminderOccurrenceController, series: ReminderSeriesActions,
    todayFromHeader: List<HomeSlot>? = null,
    homePrefs: android.content.SharedPreferences? = null
) {
    val current = weekMonday(now.toLocalDate())
    var future by rememberSaveable { mutableStateOf<String?>(null) }
    // A day is expanded by default. Store only local user choices by calendar
    // identity, never by occurrence count or transient position in the list.
    // The existing saveable state holder preserves them across navigation and
    // new Room/sync rows without touching the underlying reminders.
    var collapsedDays by rememberSaveable { mutableStateOf(arrayListOf<String>()) }
    val requested = future?.let(LocalDate::parse)?.takeIf { it > current } ?: current
    fun select(date: LocalDate) { future = date.takeIf { it > current }?.toString() }
    LaunchedEffect(current) { if (requested == current) future = null }
    val today = todayFromHeader ?: remember(rows, actions, now.toLocalDate(), now.zone) { homeAgenda(rows, actions, now).today }
    // Changing only the current minute updates attention, not the seven-day cadence.
    // Build and group the future dates once per changed rows/date/zone/selection.
    val calendar = if (week) remember(rows, actions, now.toLocalDate(), now.zone, requested) {
        calendarDays(rows, actions.groupBy { it.seriesId }, now, requested)
    } else null
    val plan = calendar?.let { remember(it, today, now, requested) { assembleWeek(requested, current, today, it, now) } }
    var message by remember { mutableStateOf<String?>(null) }
    var menu by remember { mutableStateOf<HomeSlot?>(null) }
    fun open(row: HomeSlot) {
        message = null
        menu = row
    }
    menu?.let { row ->
        HomeReminderMenu(row, controller, series, onSeriesChange = { action ->
            menu = null
            try { action() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (blocked: ReminderChangeBlocked) { message = blocked.reason }
            catch (_: Exception) { message = "Не удалось изменить напоминание" }
        }) { menu = null }
    }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    fun complete(row: HomeSlot) {
        if (busy) return
        busy = true
        message = null
        scope.launch {
            try {
                val target = controller.plan(row.target())
                message = if (target == null) "Срабатывание уже изменилось. Обновите список."
                    else controller.complete(target).message
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { message = "Не удалось изменить срабатывание" }
            finally { busy = false }
        }
    }
    var overdueCollapsed by remember { mutableStateOf(homePrefs?.getBoolean("overdue_collapsed", false) ?: false) }
    var upcomingCollapsed by remember { mutableStateOf(homePrefs?.getBoolean("upcoming_collapsed", false) ?: false) }
    val overdue = today.filter { it.isDue(now) }
    val upcoming = today.filterNot { it.isDue(now) }
    val visibleToday = (if (overdueCollapsed) emptyList() else overdue) +
        (if (upcomingCollapsed) emptyList() else upcoming)
    val visible = if (plan != null) plan.overdue + plan.days
        .filterNot { it.date.toString() in collapsedDays }.flatMap { it.slots } else visibleToday
    val keys = visible.map { it.item.id to it.slot }
    val enabled = !busy && menu == null
    // The compact visual polish belongs to the home dashboard only. Keep
    // the dedicated reminders screen unchanged despite using these same rows.
    val compactHome = homePrefs != null
    var keyboardTarget by remember { mutableStateOf<Pair<String, LocalDateTime>?>(null) }
    var keyboardIndex by remember { mutableIntStateOf(0) }
    LaunchedEffect(week) { keyboardTarget = null }
    val fallback = keyboardTarget?.takeIf { it !in keys }?.let { keys.getOrNull(minOf(keys.lastIndex, keyboardIndex)) }
    val renderSlots: @Composable (List<HomeSlot>, Boolean) -> Unit = { slots, showDate ->
        slots.forEach { row ->
            key(row.item.id, row.slot) {
                val identity = row.item.id to row.slot
                val focus = remember { FocusRequester() }
                LaunchedEffect(fallback, enabled) {
                    if (enabled && fallback == identity) focus.requestFocus()
                }
                Row(Modifier.fillMaxWidth().heightIn(min = if (compactHome) 48.dp else 52.dp)
                    .testTag("agenda-row-${row.item.id}-${row.slot}").onFocusChanged {
                    if (it.hasFocus) {
                        keyboardTarget = identity
                        keyboardIndex = keys.indexOf(identity)
                    }
                }, verticalAlignment = Alignment.CenterVertically) {
                    HomeActionLabel(
                        row.item, row.label(!showDate), "home-actions-${row.item.id}-${row.slot}",
                        enabled, highlighted = true, focus = focus, compactHome = compactHome,
                        origin = row.takeIf { it.slot != it.time && it.exception != null }?.let {
                            val reason = if (it.exception?.stateValue() == OccurrenceState.MOVED) "Перенесено" else "Отложено"
                            val from = if (it.slot.toLocalDate() == it.time.toLocalDate())
                                it.slot.format(DateTimeFormatter.ofPattern("HH:mm")) else ReminderDates.formatDisplay(it.slots.single())
                            "$reason с $from"
                        }, overdueColor = row.overdueColor(now, LocalHubDark.current)
                    ) { open(row) }
                    // Material's default minimum interaction layout can reserve 48 dp
                    // while exposing a smaller semantic button. Make the compact row's
                    // actual action box explicit without enlarging its visible glyph.
                    val actionSize = if (compactHome) Modifier.size(48.dp) else Modifier
                    IconButton(enabled = enabled, onClick = { complete(row) },
                        modifier = actionSize.testTag("home-done-${row.item.id}-${row.slot}")) {
                        OutlineIcon(HubIcon.CHECK, "Выполнить: ${row.item.title}", color = MaterialTheme.colorScheme.primary,
                            size = if (compactHome) 20.dp else 24.dp)
                    }
                    IconButton(enabled = enabled, onClick = { open(row) },
                        modifier = actionSize.testTag("home-more-${row.item.id}-${row.slot}")) {
                        OutlineIcon(HubIcon.MORE_VERTICAL, "Действия с напоминанием ${row.item.title}")
                    }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            }
        }
    }
    if (plan == null) {
        Text(now.format(DateTimeFormatter.ofPattern("EEEE, d MMMM", russian)),
            color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
        if (today.isEmpty()) Text("На сегодня дел нет", style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(vertical = 8.dp))
        if (today.isNotEmpty()) {
            if (overdue.isNotEmpty()) {
                TodayGroupHeader("Просроченные", overdue.size, "overdue", !overdueCollapsed, enabled,
                    overdue = true, onToggle = {
                        keyboardTarget = null
                        overdueCollapsed = !overdueCollapsed
                        homePrefs?.edit()?.putBoolean("overdue_collapsed", overdueCollapsed)?.apply()
                    })
                if (!overdueCollapsed)
                    overdue.forEach { renderSlots(listOf(it), it.time.toLocalDate() != now.toLocalDate()) }
            }
            if (upcoming.isNotEmpty()) {
                Spacer(Modifier.height(4.dp))
                TodayGroupHeader("Предстоящие", upcoming.size, "upcoming", !upcomingCollapsed, enabled,
                    overdue = false, onToggle = {
                        keyboardTarget = null
                        upcomingCollapsed = !upcomingCollapsed
                        homePrefs?.edit()?.putBoolean("upcoming_collapsed", upcomingCollapsed)?.apply()
                    })
                if (!upcomingCollapsed) renderSlots(upcoming, false)
            }
        }
    } else {
        WeekHeader(plan.monday, current, onSelect = {
            keyboardTarget = null
            message = null
            select(it)
        })
        if (plan.monday == current && plan.overdue.isNotEmpty()) {
            Text("Просроченные · ${plan.overdue.size}", style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(vertical = 8.dp))
            renderSlots(plan.overdue, true)
        }
        for (group in plan.days) key(group.date) {
            val dayKey = group.date.toString()
            val expanded = dayKey !in collapsedDays
            Spacer(Modifier.height(4.dp))
            WeekDayHeader(group, isToday = group.date == now.toLocalDate(),
                canAdd = group.date >= now.toLocalDate(), expanded = expanded, enabled = enabled,
                onToggle = {
                    // Do not send focus to another occurrence when a user has
                    // intentionally hidden the rows they previously focused.
                    keyboardTarget = null
                    collapsedDays = ArrayList(if (expanded) collapsedDays + dayKey else collapsedDays - dayKey)
                }, onAdd = { series.edit(creationDay = group.date) })
            if (expanded) renderSlots(group.slots, false)
        }
    }
    message?.let { error ->
        LaunchedEffect(error) {
            series.snackbar.showSnackbar(error)
            if (message == error) message = null
        }
    }
}

/** Same visual language as Week day groups. Both groups default to expanded. */
@Composable
private fun TodayGroupHeader(title: String, count: Int, id: String, expanded: Boolean,
    enabled: Boolean, overdue: Boolean, onToggle: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val titleColor = if (overdue) colors.error else colors.onSurface
    Row(Modifier.fillMaxWidth().testTag("home-group-$id").heightIn(min = 40.dp)
        .clip(RoundedCornerShape(8.dp)).background(colors.surfaceContainerHigh)
        .semantics { stateDescription = if (expanded) "Развёрнуто" else "Свёрнуто" }
        .clickable(enabled = enabled, role = Role.Button,
            onClickLabel = if (expanded) "Свернуть $title" else "Развернуть $title", onClick = onToggle)
        .padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        OutlineIcon(if (expanded) HubIcon.DOWN else HubIcon.CHEVRON, color = titleColor, size = 20.dp)
        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, color = titleColor)
        Text(count.toString(), style = MaterialTheme.typography.bodySmall,
            color = colors.onSurfaceVariant, modifier = Modifier.testTag("home-count-$id"))
    }
}

/** Shared, compact day affordance. The add action is a sibling, not part of the toggle target. */
@Composable
private fun WeekDayHeader(
    group: WeekDay, isToday: Boolean, canAdd: Boolean, expanded: Boolean, enabled: Boolean,
    onToggle: () -> Unit, onAdd: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val hasRows = group.slots.isNotEmpty()
    val shape = RoundedCornerShape(8.dp)
    val minHeight = if (!hasRows && !canAdd) 40.dp else 48.dp
    val title = group.date.format(DateTimeFormatter.ofPattern("EEEE, d MMM", russian))
        .replaceFirstChar { it.uppercase(russian) }
    val background = if (isToday) {
        if (LocalHubDark.current) lerp(colors.primaryContainer, colors.primary, .12f) else colors.primaryContainer
    } else colors.surfaceContainerHigh
    val titleColor = if (isToday) colors.onPrimaryContainer else colors.onSurface
    Row(Modifier.fillMaxWidth().testTag("week-day-${group.date}").heightIn(min = minHeight)
        .clip(shape).background(background), verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).heightIn(min = minHeight)
            .then(if (hasRows) Modifier.testTag("week-toggle-${group.date}")
                .semantics { stateDescription = if (expanded) "Развёрнуто" else "Свёрнуто" }
                .clickable(enabled = enabled, role = Role.Button,
                    onClickLabel = if (expanded) "Свернуть день" else "Развернуть день", onClick = onToggle)
            else Modifier)
            .padding(start = 8.dp, end = if (canAdd) 0.dp else 8.dp),
            verticalAlignment = Alignment.CenterVertically) {
            if (hasRows) {
                Box(Modifier.testTag("week-arrow-${group.date}")) {
                    OutlineIcon(if (expanded) HubIcon.DOWN else HubIcon.CHEVRON,
                        color = if (isToday) titleColor else colors.onSurfaceVariant, size = 20.dp)
                }
                Spacer(Modifier.width(6.dp))
            }
            Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall,
                color = titleColor)
            Spacer(Modifier.width(4.dp))
            Text(if (hasRows) group.slots.size.toString() else "Нет дел",
                color = if (isToday) titleColor else colors.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.testTag("week-count-${group.date}"))
        }
        if (canAdd) IconButton(enabled = enabled, onClick = onAdd,
            modifier = Modifier.testTag("week-add-${group.date}")) {
            OutlineIcon(HubIcon.ADD, "Добавить на ${group.date}", color = colors.primary)
        }
    }
}

@Composable
private fun WeekHeader(monday: LocalDate, current: LocalDate, onSelect: (LocalDate) -> Unit) {
    val colors = MaterialTheme.colorScheme
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val fontScale = androidx.compose.ui.platform.LocalDensity.current.fontScale
        val compact = maxWidth < 345.dp || fontScale > 1.1f || monday != current
        val label = weekRange(monday, compact)
        // Retain the single navigation line even across years at large system
        // font scales. Full unabridged dates are always spoken by TalkBack.
        val available = (maxWidth - (if (monday == current) 96.dp else 144.dp)).value
        val compactFont = minOf(14f, (available / (label.length * .6f * fontScale)).coerceAtLeast(8f)).sp
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            IconButton(enabled = monday > current, onClick = { onSelect(monday.minusWeeks(1)) },
                modifier = Modifier.testTag("week-previous")) { OutlineIcon(HubIcon.BACK, "Предыдущая неделя") }
            Text(label, modifier = Modifier.weight(1f).testTag("week-range").semantics {
                contentDescription = weekRange(monday)
                stateDescription = if (monday == current) "Текущая неделя" else "Будущая неделя"
            }, maxLines = 1, overflow = TextOverflow.Ellipsis,
                style = if (compact) MaterialTheme.typography.bodySmall else MaterialTheme.typography.titleSmall,
                fontSize = if (compact) compactFont else MaterialTheme.typography.titleSmall.fontSize,
                color = if (monday == current) colors.primary else colors.onSurface)
            if (monday != current) IconButton(onClick = { onSelect(current) }, modifier = Modifier.testTag("week-current")) {
                OutlineIcon(HubIcon.CALENDAR_CLOCK, "К текущей неделе")
            }
            IconButton(onClick = { onSelect(monday.plusWeeks(1)) }, modifier = Modifier.testTag("week-next")) {
                OutlineIcon(HubIcon.CHEVRON, "Следующая неделя")
            }
        }
    }
    HorizontalDivider(color = colors.outlineVariant)
}

@Composable
private fun RowScope.HomeActionLabel(
    item: ReminderEntity, subtitle: String, tag: String, enabled: Boolean, highlighted: Boolean,
    focus: FocusRequester, compactHome: Boolean, origin: String? = null, overdueColor: Color? = null, onClick: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.weight(1f).testTag(tag).focusRequester(focus)
            .clickable(enabled = enabled, role = Role.Button, onClickLabel = "Действия с напоминанием", onClick = onClick)
            .heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(item.title, maxLines = 2, overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.titleSmall, color = Color.Unspecified)
            ReminderTimeLine(subtitle, item.repeatLabel(),
                if (highlighted) {
                    if (compactHome && LocalHubDark.current) colors.onPrimaryContainer else colors.primary
                } else colors.onSurfaceVariant,
                onHome = true, timeColor = overdueColor)
            if (origin != null) Text(origin, maxLines = 1, overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        }
    }
}

@Composable
private fun HomeReminderMenu(
    row: HomeSlot,
    controller: ReminderOccurrenceController,
    series: ReminderSeriesActions,
    onSeriesChange: suspend (suspend () -> Unit) -> Unit,
    onDismiss: () -> Unit
) {
    val item = row.item
    val repeating = RepeatRule.fromKey(item.repeat) != RepeatRule.ONCE
    val inboxAllowed by series.inboxAllowed.collectAsState(initial = false)
    val seriesActions: @Composable (OccurrencePlan?) -> Unit = { plan ->
        Text(if (repeating) "СЕРИЯ" else "НАПОМИНАНИЕ", style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(vertical = 8.dp))
        AgendaCommand(HubIcon.EDIT, "home-edit", if (repeating) "Изменить серию" else "Изменить напоминание") {
            onDismiss()
            series.edit(item.id)
        }
        if (item.explicitlyActive) AgendaCommand(HubIcon.PAUSE, "home-disable",
            if (repeating) "Выключить серию" else "Выключить напоминание") {
            series.changeFromHome { onSeriesChange { series.disable(item, plan) } }
        }
        if (inboxAllowed && item.canReturnToInbox(false) && (!repeating || plan != null))
            AgendaCommand(HubIcon.LIST, "home-inbox", if (repeating) "Всю серию в Inbox" else "В Inbox") {
                onDismiss(); series.confirmReturnToInbox(item, plan?.exceptions)
            }
        HorizontalDivider()
        AgendaCommand(HubIcon.DELETE, "home-delete", if (repeating) "Удалить всю серию" else "Удалить напоминание") {
            onDismiss()
            series.requestDelete(item, plan)
        }
    }
    // Keep the exact original slot even for moved occurrences and for the second
    // or later row of the same hourly series. Never look up the "next" slot here.
    ReminderOccurrenceDialogs(
        controller = controller,
        listTarget = row.target(),
        scheduleSummary = item.scheduleSummary(),
        notificationRequest = null,
        intervals = SnoozeIntervalStore.get(LocalContext.current).intervals(),
        seriesActions = seriesActions,
        details = ReminderOccurrenceDetails(
            type = item.scheduleSummary(), original = row.slot, current = row.time,
            lastChange = when (row.exception?.stateValue()) {
                OccurrenceState.SNOOZED -> "Отложено"
                OccurrenceState.MOVED -> "Перенесено"
                else -> null
            }
        ),
        onFinished = onDismiss
    )
}
