package dev.mishakov.pockethub.ui

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.error as fieldError
import androidx.compose.foundation.layout.sizeIn
import dev.mishakov.pockethub.data.hasSameSchedule
import dev.mishakov.pockethub.ui.theme.OutlineIcon
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import dev.mishakov.pockethub.data.requiresFreshDeadline
import dev.mishakov.pockethub.data.ReminderEntity
import dev.mishakov.pockethub.data.ReminderOccurrenceEntity
import dev.mishakov.pockethub.data.NEW_DEADLINE_REQUIRED
import dev.mishakov.pockethub.data.ReminderChangeBlocked
import dev.mishakov.pockethub.model.ReminderDates
import dev.mishakov.pockethub.model.RepeatRule
import androidx.compose.material3.Button
import dev.mishakov.pockethub.ui.theme.HubCard
import dev.mishakov.pockethub.ui.theme.HubDivider
import dev.mishakov.pockethub.ui.theme.HubHeader
import dev.mishakov.pockethub.ui.theme.HubIcon
import dev.mishakov.pockethub.ui.theme.HubSpacing
import dev.mishakov.pockethub.ui.theme.HubSwitch
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private val dayMonth = DateTimeFormatter.ofPattern("d MMMM", Locale.forLanguageTag("ru-RU"))
private val dayMonthYear = DateTimeFormatter.ofPattern("d MMMM yyyy", Locale.forLanguageTag("ru-RU"))
private val hoursMinutes = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)

internal val weekdayLabels = listOf("Пн", "Вт", "Ср", "Чт", "Пт", "Сб", "Вс")
private val weekdayNames = listOf("Понедельник", "Вторник", "Среда", "Четверг", "Пятница", "Суббота", "Воскресенье")
internal fun quietHourLabel(hour: Int) = "${hour.toString().padStart(2, '0')}:00"

@Composable
internal fun ReminderEditorScreen(
    initial: ReminderEntity?,
    completed: Boolean = false,
    restart: Boolean = false,
    creationDay: java.time.LocalDate? = null,
    exceptions: List<ReminderOccurrenceEntity> = emptyList(),
    inboxAllowed: Boolean = true,
    onClose: () -> Unit,
    onSave: suspend (ReminderEntity, Boolean) -> Unit
) {
    val focus = LocalFocusManager.current
    val scope = rememberCoroutineScope()
    val colors = MaterialTheme.colorScheme
    val opened = rememberSaveable(initial?.id) { ReminderDates.formatStorage(LocalDateTime.now()) }
    val openedAt = checkNotNull(ReminderDates.parseStorage(opened))
    val proposed = creationTime(openedAt, creationDay)
    val initialTitle by rememberSaveable(initial?.id) { mutableStateOf(initial?.title.orEmpty()) }
    val initialDue by rememberSaveable(initial?.id) {
        mutableStateOf(
            initial?.dueLocal?.takeIf { ReminderDates.parseStorage(it) != null }
                ?: ReminderDates.formatStorage(proposed ?: openedAt)
        )
    }
    val initialRepeat by rememberSaveable(initial?.id) { mutableStateOf(RepeatRule.fromKey(initial?.repeat.orEmpty()).key) }
    val initialHours by rememberSaveable(initial?.id) { mutableStateOf((initial?.hourInterval?.takeIf { initial.repeat == RepeatRule.HOURLY.key } ?: 1).toString()) }
    val initialActive by rememberSaveable(initial?.id) { mutableStateOf(!completed && (initial?.explicitlyActive ?: true)) }
    val initialWeekdays by rememberSaveable(initial?.id) { mutableStateOf(initial?.repeatWeekdays ?: 0) }
    val initialQuietStart by rememberSaveable(initial?.id) { mutableStateOf(initial?.quietStartHour) }
    val initialQuietEnd by rememberSaveable(initial?.id) { mutableStateOf(initial?.quietEndHour) }
    val id by rememberSaveable(initial?.id) { mutableStateOf(initial?.id ?: UUID.randomUUID().toString()) }

    var noDeadline by rememberSaveable(initial?.id) { mutableStateOf(initial?.kind == "inbox") }
    val draftEpoch = rememberSaveable(initial?.id) { initial?.scheduleEpoch ?: UUID.randomUUID().toString() }
    val canChangeMode = inboxAllowed && (initial == null || initial.kind == "inbox" || initial.repeat == "once" && initial.explicitlyActive && !completed)
    var confirmInbox by remember { mutableStateOf(false) }
    var title by rememberSaveable(initial?.id) { mutableStateOf(initialTitle) }
    var dueLocal by rememberSaveable(initial?.id) { mutableStateOf(initialDue) }
    var timeChosen by rememberSaveable(initial?.id) { mutableStateOf(initial != null) }
    var noTimeToday by rememberSaveable(initial?.id) { mutableStateOf(initial == null && proposed == null) }
    var repeatKey by rememberSaveable(initial?.id) { mutableStateOf(initialRepeat) }
    var hourlyText by rememberSaveable(initial?.id) { mutableStateOf(initialHours) }
    var active by rememberSaveable(initial?.id) { mutableStateOf(restart || initialActive) }
    var weekdays by rememberSaveable(initial?.id) { mutableStateOf(initialWeekdays) }
    var daysInitialized by rememberSaveable(initial?.id) { mutableStateOf(initialRepeat == RepeatRule.CUSTOM_WEEKDAYS.key) }
    var quietEnabled by rememberSaveable(initial?.id) { mutableStateOf(initialQuietStart != null && initialQuietEnd != null) }
    var quietStart by rememberSaveable(initial?.id) { mutableStateOf(initialQuietStart ?: 22) }
    var quietEnd by rememberSaveable(initial?.id) { mutableStateOf(initialQuietEnd ?: 9) }
    var quietPicker by rememberSaveable(initial?.id) { mutableStateOf<String?>(null) }
    var confirmDiscard by rememberSaveable(initial?.id) { mutableStateOf(false) }
    var dropdownOpen by remember { mutableStateOf(false) }
    var dateDialogOpen by remember { mutableStateOf(false) }
    var timeDialogOpen by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    val prefs = LocalContext.current.getSharedPreferences("reminder_editor", Context.MODE_PRIVATE)
    var choices by remember { mutableStateOf(QuickTime.decode(prefs.getString("times", null))) }
    var settings by remember { mutableStateOf(false) }
    var intervalPicker by remember { mutableStateOf(false) }
    var attempted by rememberSaveable { mutableStateOf(false) }
    var now by remember { mutableStateOf(LocalDateTime.now()) }
    LaunchedEffect(now) {
        kotlinx.coroutines.delay((60 - now.second) * 1000L)
        now = LocalDateTime.now()
    }
    var error by rememberSaveable { mutableStateOf<String?>(null) }

    val due = checkNotNull(ReminderDates.parseStorage(dueLocal))
    val repeat = RepeatRule.fromKey(repeatKey)
    val hasQuietHours = repeat == RepeatRule.HOURLY && quietEnabled
    val startHour = quietStart.takeIf { hasQuietHours }
    val endHour = quietEnd.takeIf { hasQuietHours }
    val dirty = noDeadline != (initial?.kind == "inbox") || title != initialTitle || dueLocal != initialDue || repeatKey != initialRepeat ||
        (repeat == RepeatRule.HOURLY && (hourlyText != initialHours || startHour != initialQuietStart || endHour != initialQuietEnd)) ||
        (repeat == RepeatRule.CUSTOM_WEEKDAYS && weekdays != initialWeekdays) || active != initialActive

    fun requestClose() {
        if (saving) return
        if (dirty) confirmDiscard = true else onClose()
    }
    BackHandler { requestClose() }

    val draft = EditorDraft(title, due, repeat, active, hourlyText.toIntOrNull(), weekdays, startHour, endHour)
    val item = if (noDeadline) ReminderEntity(id, title.trim(), null, "once", true, null, null,
        kind = "inbox", inboxRank = initial?.inboxRank ?: 0, scheduleEpoch = draftEpoch)
    else draft.item(id, initial)
    val needsFreshDeadline = initial?.requiresFreshDeadline(exceptions, now) == true
    val heading = when {
        initial == null -> "Новое напоминание"
        restart || active && (completed || needsFreshDeadline) -> "Назначить новый срок"
        initial.repeat != RepeatRule.ONCE.key -> "Редактирование серии"
        else -> "Редактирование"
    }
    val preview = if (initial != null && initial.hasSameSchedule(item)) initial else item
    val next = remember(preview, now, exceptions) { preview.nextPlan(now, exceptions = exceptions) }
    val problem = if (noDeadline) when {
        title.isBlank() -> EditorProblem(EditorField.TITLE, "Введите название")
        title.trim().length > 200 && title != initialTitle -> EditorProblem(EditorField.TITLE, "Название должно содержать не более 200 символов")
        else -> null
    } else draft.problem(item, initial, completed, restart, now, needsFreshDeadline)
    val needsDeadline = !noDeadline && draft.deadlineProblem(item, initial, completed, restart, now, needsFreshDeadline) == NEW_DEADLINE_REQUIRED
    val deadlineError = when {
        needsDeadline -> NEW_DEADLINE_REQUIRED
        noTimeToday -> "Сегодня не осталось времени. Выберите другую дату"
        else -> problem?.takeIf { it.field == EditorField.DEADLINE && attempted }?.message
    }
    val showProblem = attempted || item.title.length > 200 || problem?.field == EditorField.DAYS || problem?.field == EditorField.QUIET
    val focusTargets = remember { EditorField.entries.associateWith { FocusRequester() } }
    val scrollTargets = remember { EditorField.entries.associateWith { BringIntoViewRequester() } }
    fun Modifier.target(field: EditorField) = focusRequester(focusTargets.getValue(field))
        .bringIntoViewRequester(scrollTargets.getValue(field))
    fun message(field: EditorField) = problem?.takeIf { showProblem && it.field == field }?.message
    fun save(confirmed: Boolean = false) {
        if (saving) return
        attempted = true
        now = LocalDateTime.now()
        (if (noDeadline) problem else draft.problem(item, initial, completed, restart, now, needsFreshDeadline))?.let { issue ->
            focusTargets.getValue(issue.field).requestFocus()
            scope.launch { scrollTargets.getValue(issue.field).bringIntoView() }
            return
        }
        if (!confirmed && noDeadline && initial != null && initial.kind != "inbox") { confirmInbox = true; return }
        saving = true
        scope.launch {
            try {
                onSave(item, active != initialActive)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (blocked: ReminderChangeBlocked) {
                error = blocked.reason
            } catch (_: Exception) {
                error = "Не удалось сохранить. Попробуйте ещё раз."
            } finally {
                saving = false
            }
        }
    }

    Scaffold { insets ->
        Column(Modifier.fillMaxSize().padding(insets).consumeWindowInsets(insets).imePadding()) {
            HubHeader(heading, onBack = ::requestClose, action = {
                if (!noDeadline) IconButton(onClick = { focus.clearFocus(); settings = true }, enabled = !saving) {
                    OutlineIcon(HubIcon.SETTINGS, "Настроить быстрый выбор времени")
                }
            })
            Column(
                Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState())
                    .padding(horizontal = HubSpacing.page, vertical = HubSpacing.gap),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                if (needsDeadline) EditorError(NEW_DEADLINE_REQUIRED)
                HubCard(Modifier.fillMaxWidth(), bordered = true) {
                    Column(
                        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalArrangement = Arrangement.spacedBy(7.dp)
                    ) {
                        Text("Название", style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                        BasicTextField(
                            value = title,
                            onValueChange = { title = it; error = null },
                            enabled = !saving,
                            singleLine = true,
                            textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface),
                            cursorBrush = SolidColor(colors.primary),
                            keyboardOptions = KeyboardOptions(
                                capitalization = KeyboardCapitalization.Sentences,
                                imeAction = ImeAction.Done
                            ),
                            keyboardActions = KeyboardActions(onDone = { focus.clearFocus() }),
                            modifier = Modifier.fillMaxWidth().heightIn(min = 28.dp).target(EditorField.TITLE).testTag("reminder-title")
                                .semantics { contentDescription = "Название"; message(EditorField.TITLE)?.let { fieldError(it) } },
                            decorationBox = { field ->
                                Box(contentAlignment = Alignment.CenterStart) {
                                    if (title.isEmpty() && message(EditorField.TITLE) == null) {
                                        Text("Введите название", color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodyLarge)
                                    }
                                    field()
                                }
                            }
                        )
                        message(EditorField.TITLE)?.let { EditorError(it) }
                    }
                }

                if (canChangeMode || noDeadline) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    androidx.compose.material3.FilterChip(!noDeadline, { noDeadline = false; error = null }, { Text("По расписанию") }, modifier = Modifier.weight(1f), enabled = canChangeMode && !saving)
                    androidx.compose.material3.FilterChip(noDeadline, { noDeadline = true; error = null }, { Text("Без срока · Inbox") }, modifier = Modifier.weight(1f).testTag("editor-inbox"), enabled = canChangeMode && !saving)
                }
                if (!noDeadline) {
                HubCard(Modifier.fillMaxWidth(), bordered = deadlineError != null, borderColor = colors.error) {
                    Column {
                        val date = weekdayLabels[due.dayOfWeek.value - 1] + ", " +
                            due.format(if (due.year == now.year) dayMonth else dayMonthYear)
                        EditorRow(HubIcon.CALENDAR, "Дата", date, !saving,
                            Modifier.target(EditorField.DEADLINE).testTag("setting-Дата")
                                .semantics { deadlineError?.let { fieldError(it) } }
                        ) { focus.clearFocus(); dateDialogOpen = true }
                        HubDivider()
                        EditorRow(HubIcon.CLOCK, "Время", due.format(hoursMinutes), !saving,
                            Modifier.testTag("setting-Время").semantics { deadlineError?.let { fieldError(it) } }
                        ) { focus.clearFocus(); timeDialogOpen = true }
                    }
                }
                if (!needsDeadline && deadlineError != null) EditorError(deadlineError)
                QuickTimeButtons(choices, !saving) { choice ->
                    focus.clearFocus()
                    now = LocalDateTime.now()
                    val resolved = choice.resolve(due, now)
                    if (resolved == null) error = "Слишком большой интервал" else {
                        timeChosen = true
                    noTimeToday = false
                    dueLocal = ReminderDates.formatStorage(resolved)
                        error = null
                    }
                }

                HubCard(Modifier.fillMaxWidth()) {
                    Column {
                        Box {
                            val repeatLabel = if (repeat == RepeatRule.HOURLY && hourlyText != "1")
                                "Каждые $hourlyText ч" else repeat.editorLabel()
                            EditorRow(HubIcon.REPEAT, "Повтор", repeatLabel, !saving) {
                                focus.clearFocus(); dropdownOpen = true
                            }
                            DropdownMenu(expanded = dropdownOpen, onDismissRequest = { dropdownOpen = false }) {
                                RepeatRule.entries.forEach { rule ->
                                    DropdownMenuItem(
                                        text = { Text(rule.editorLabel()) },
                                        onClick = {
                                            if (rule == RepeatRule.CUSTOM_WEEKDAYS && !daysInitialized) {
                                                weekdays = 1 shl (due.dayOfWeek.value - 1)
                                                daysInitialized = true
                                            }
                                            repeatKey = rule.key
                                            dropdownOpen = false
                                            error = null
                                        }
                                    )
                                }
                            }
                        }
                        if (repeat == RepeatRule.HOURLY) {
                            HubDivider()
                            Box {
                                EditorRow(null, "Интервал", if (hourlyText == "1") "1 час" else "$hourlyText ч",
                                    !saving, Modifier.target(EditorField.INTERVAL)) { intervalPicker = true }
                                DropdownMenu(expanded = intervalPicker, onDismissRequest = { intervalPicker = false }) {
                                    (1..24).forEach { hours ->
                                        DropdownMenuItem(
                                            text = { Text(if (hours == 1) "1 час" else "$hours ч") },
                                            onClick = { hourlyText = hours.toString(); intervalPicker = false; error = null }
                                        )
                                    }
                                }
                            }
                            message(EditorField.INTERVAL)?.let { EditorError(it) }
                            HubDivider()
                            Row(
                                Modifier.fillMaxWidth().heightIn(min = 52.dp).padding(horizontal = HubSpacing.card),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text("Тихие часы", modifier = Modifier.weight(1f))
                                HubSwitch(
                                    quietEnabled, { quietEnabled = it; error = null },
                                    Modifier.semantics { contentDescription = "Тихие часы" }, enabled = !saving
                                )
                            }
                            if (hasQuietHours) {
                                HubDivider()
                                Row(Modifier.fillMaxWidth()) {
                                    QuietBoundary("Начало", quietStart, !saving, Modifier.weight(1f).target(EditorField.QUIET)) {
                                        focus.clearFocus(); quietPicker = "start"
                                    }
                                    QuietBoundary(if (quietEnd < quietStart) "Конец (след. день)" else "Конец",
                                        quietEnd, !saving, Modifier.weight(1f)) {
                                        focus.clearFocus(); quietPicker = "end"
                                    }
                                }
                                message(EditorField.QUIET)?.let { EditorError(it) }
                            }
                        }
                    }
                }
                if (repeat == RepeatRule.CUSTOM_WEEKDAYS) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("Дни недели", style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(1.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            weekdayLabels.forEachIndexed { index, label ->
                                val bit = 1 shl index
                                val selected = (weekdays and bit) != 0
                                Surface(
                                    selected = selected, enabled = !saving,
                                    color = if (selected) colors.primary else colors.surfaceVariant,
                                    contentColor = if (selected) colors.onPrimary else colors.onSurfaceVariant,
                                    shape = MaterialTheme.shapes.medium,
                                    onClick = { weekdays = weekdays xor bit; error = null },
                                    modifier = (if (index == 0) Modifier.target(EditorField.DAYS) else Modifier)
                                        .semantics { contentDescription = weekdayNames[index] }
                                ) {
                                    Box(Modifier.sizeIn(minWidth = 46.dp, minHeight = 48.dp), contentAlignment = Alignment.Center) {
                                        Text(label, Modifier.padding(horizontal = 5.dp))
                                    }
                                }
                            }
                        }
                        message(EditorField.DAYS)?.let { EditorError(it) }
                    }
                }
                item.calendarDescription(due, next)?.let {
                    Text(it, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                }
                if (next != null && next != due && deadlineError == null) {
                    val label = if (due.isAfter(now)) "Первое срабатывание" else "Ближайшее срабатывание"
                    val pattern = if (next.year == now.year) "dd.MM, HH:mm" else "dd.MM.yyyy, HH:mm"
                    Text("$label: ${weekdayLabels[next.dayOfWeek.value - 1].lowercase()}, ${next.format(DateTimeFormatter.ofPattern(pattern))}",
                        color = colors.primary, style = MaterialTheme.typography.bodyMedium)
                }
                if (initial != null && initial.kind != "inbox") HubCard(Modifier.fillMaxWidth()) {
                    Column {
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 52.dp).padding(horizontal = 16.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("Активно", modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                            HubSwitch(active, { active = it; error = null },
                                Modifier.target(EditorField.ACTIVE).semantics { contentDescription = "Активно" }, enabled = !saving)
                        }
                        val state = when {
                            !active && completed -> "Завершено"
                            !active && !initialActive -> "Выключено"
                            active && !completed && repeat == RepeatRule.ONCE && initial.lastHandledLocal != null &&
                                initial.repeat == repeat.key && dueLocal == initial.dueLocal ->
                                "Уведомление уже доставлено на этом устройстве."
                            else -> null
                        }
                        if (state != null) Text(state, Modifier.padding(start = 16.dp, end = 16.dp, bottom = 10.dp),
                            style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                        message(EditorField.ACTIVE)?.let { EditorError(it) }
                    }
                }
                }
            }
            HubDivider()
            error?.let { EditorError(it) }
            Button(
                onClick = { save() },
                modifier = Modifier.fillMaxWidth().padding(horizontal = HubSpacing.page, vertical = 12.dp).heightIn(min = 52.dp),
                enabled = !saving && !needsDeadline,
                shape = RoundedCornerShape(28.dp)
            ) { Text(if (saving) "Сохранение…" else "Сохранить", style = MaterialTheme.typography.titleMedium) }
        }
    }

    if (confirmInbox) androidx.compose.material3.AlertDialog(onDismissRequest = { confirmInbox = false }, title = { Text("Переместить в Inbox?") },
        text = { Text("Срок и уведомление будут отменены.") },
        confirmButton = { TextButton(onClick = { confirmInbox = false; save(true) }) { Text("В Inbox") } },
        dismissButton = { TextButton(onClick = { confirmInbox = false }) { Text("Отмена") } })
    if (settings) QuickTimesSettings(choices, dismiss = { settings = false }) { updated ->
        prefs.edit().putString("times", QuickTime.encode(updated)).apply()
        choices = updated
        settings = false
    }
    if (dateDialogOpen) {
        ReminderDateDialog(
            initial = due,
            onDismiss = { dateDialogOpen = false },
            onConfirm = { picked ->
                // Only a directly selected day receives the calendar default.
                // A manually selected clock always survives date changes.
                val selected = picked.toLocalDate()
                now = LocalDateTime.now()
                val suggestion = if (!timeChosen && initial == null) creationTime(now, selected) else picked
                noTimeToday = suggestion == null
                dueLocal = ReminderDates.formatStorage(suggestion ?: picked)
                error = null
                dateDialogOpen = false
            }
        )
    }

    if (timeDialogOpen) {
        ReminderTimeDialog(
            initialHour = due.hour,
            initialMinute = due.minute,
            onDismiss = { timeDialogOpen = false },
            onConfirm = { hour, minute ->
                timeChosen = true
                noTimeToday = false
                dueLocal = ReminderDates.formatStorage(due.withHour(hour).withMinute(minute))
                error = null
                timeDialogOpen = false
            }
        )
    }

    quietPicker?.let { boundary ->
        val pickingStart = boundary == "start"
        ReminderTimeDialog(
            initialHour = if (pickingStart) quietStart else quietEnd,
            initialMinute = 0,
            hoursOnly = true,
            title = if (pickingStart) "Начало тихих часов" else "Конец тихих часов",
            onDismiss = { quietPicker = null },
            onConfirm = { hour, _ ->
                if (pickingStart) quietStart = hour else quietEnd = hour
                error = null
                quietPicker = null
            }
        )
    }

    if (confirmDiscard) {
        AlertDialog(
            onDismissRequest = { confirmDiscard = false },
            title = { Text("Уйти без сохранения?") },
            text = { Text("Изменения в напоминании будут потеряны.") },
            confirmButton = { TextButton(onClick = onClose) { Text("Выйти без сохранения") } },
            dismissButton = { TextButton(onClick = { confirmDiscard = false }) { Text("Продолжить редактирование") } }
        )
    }
}
