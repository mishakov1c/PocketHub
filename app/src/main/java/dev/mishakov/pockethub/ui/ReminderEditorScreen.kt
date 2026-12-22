package dev.mishakov.pockethub.ui

import androidx.activity.compose.BackHandler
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
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import dev.mishakov.pockethub.data.ReminderEntity
import dev.mishakov.pockethub.data.NEW_DEADLINE_REQUIRED
import dev.mishakov.pockethub.data.ReminderChangeBlocked
import dev.mishakov.pockethub.data.ScheduleIssue
import dev.mishakov.pockethub.data.scheduleIssue
import dev.mishakov.pockethub.model.ReminderDates
import dev.mishakov.pockethub.model.RepeatRule
import dev.mishakov.pockethub.ui.theme.HubActionButton
import dev.mishakov.pockethub.ui.theme.HubCard
import dev.mishakov.pockethub.ui.theme.HubDivider
import dev.mishakov.pockethub.ui.theme.HubHeader
import dev.mishakov.pockethub.ui.theme.HubIcon
import dev.mishakov.pockethub.ui.theme.HubPreferenceRow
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
    onClose: () -> Unit,
    onSave: suspend (ReminderEntity, Boolean) -> Unit
) {
    val focus = LocalFocusManager.current
    val scope = rememberCoroutineScope()
    val colors = MaterialTheme.colorScheme
    val initialTitle by rememberSaveable(initial?.id) { mutableStateOf(initial?.title.orEmpty()) }
    val initialDue by rememberSaveable(initial?.id) {
        mutableStateOf(
            initial?.dueLocal?.takeIf { ReminderDates.parseStorage(it) != null }
                ?: ReminderDates.formatStorage(LocalDateTime.now().plusHours(1).withMinute(0))
        )
    }
    val initialRepeat by rememberSaveable(initial?.id) { mutableStateOf(RepeatRule.fromKey(initial?.repeat.orEmpty()).key) }
    val initialHours by rememberSaveable(initial?.id) { mutableStateOf((initial?.hourInterval ?: 2).toString()) }
    val initialActive by rememberSaveable(initial?.id) { mutableStateOf(!completed && (initial?.explicitlyActive ?: true)) }
    val initialWeekdays by rememberSaveable(initial?.id) { mutableStateOf(initial?.repeatWeekdays ?: 0) }
    val initialQuietStart by rememberSaveable(initial?.id) { mutableStateOf(initial?.quietStartHour) }
    val initialQuietEnd by rememberSaveable(initial?.id) { mutableStateOf(initial?.quietEndHour) }
    val id by rememberSaveable(initial?.id) { mutableStateOf(initial?.id ?: UUID.randomUUID().toString()) }

    var title by rememberSaveable(initial?.id) { mutableStateOf(initialTitle) }
    var dueLocal by rememberSaveable(initial?.id) { mutableStateOf(initialDue) }
    var repeatKey by rememberSaveable(initial?.id) { mutableStateOf(initialRepeat) }
    var hourlyText by rememberSaveable(initial?.id) { mutableStateOf(initialHours) }
    var active by rememberSaveable(initial?.id) { mutableStateOf(restart || initialActive) }
    var weekdays by rememberSaveable(initial?.id) { mutableStateOf(initialWeekdays) }
    var quietEnabled by rememberSaveable(initial?.id) { mutableStateOf(initialQuietStart != null && initialQuietEnd != null) }
    var quietStart by rememberSaveable(initial?.id) { mutableStateOf(initialQuietStart ?: 22) }
    var quietEnd by rememberSaveable(initial?.id) { mutableStateOf(initialQuietEnd ?: 9) }
    var quietPicker by rememberSaveable(initial?.id) { mutableStateOf<String?>(null) }
    var confirmDiscard by rememberSaveable(initial?.id) { mutableStateOf(false) }
    var dropdownOpen by remember { mutableStateOf(false) }
    var dateDialogOpen by remember { mutableStateOf(false) }
    var timeDialogOpen by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var error by rememberSaveable { mutableStateOf<String?>(null) }

    val due = checkNotNull(ReminderDates.parseStorage(dueLocal))
    val repeat = RepeatRule.fromKey(repeatKey)
    val hasQuietHours = repeat == RepeatRule.HOURLY && quietEnabled
    val startHour = quietStart.takeIf { hasQuietHours }
    val endHour = quietEnd.takeIf { hasQuietHours }
    val dirty = title != initialTitle || dueLocal != initialDue || repeatKey != initialRepeat ||
        (repeat == RepeatRule.HOURLY && (hourlyText != initialHours || startHour != initialQuietStart || endHour != initialQuietEnd)) ||
        (repeat == RepeatRule.CUSTOM_WEEKDAYS && weekdays != initialWeekdays) || active != initialActive

    fun requestClose() {
        if (saving) return
        if (dirty) confirmDiscard = true else onClose()
    }
    BackHandler { requestClose() }

    fun save() {
        val normalizedTitle = title.trim()
        val sameAnchorAndRule = initial != null && dueLocal == initial.dueLocal && repeat.key == initial.repeat
        val requiresFuture = initial == null || dueLocal != initial.dueLocal || (repeat == RepeatRule.ONCE && !sameAnchorAndRule)
        val item = ReminderEntity(
            id = id,
            title = normalizedTitle,
            dueLocal = dueLocal,
            repeat = repeat.key,
            active = active,
            repeatDay = if (sameAnchorAndRule) initial.repeatDay else ReminderDates.repeatDay(repeat, due),
            repeatMonth = if (sameAnchorAndRule) initial.repeatMonth else ReminderDates.repeatMonth(repeat, due),
            hourInterval = when {
                repeat == RepeatRule.HOURLY -> hourlyText.toIntOrNull()
                sameAnchorAndRule -> initial.hourInterval
                else -> null
            },
            repeatWeekdays = weekdays.takeIf { repeat == RepeatRule.CUSTOM_WEEKDAYS },
            quietStartHour = startHour,
            quietEndHour = endHour
        )
        error = when {
            normalizedTitle.isEmpty() -> "Введите название"
            completed && !active && (restart || !sameAnchorAndRule) -> "Для нового срока включите напоминание"
            completed && (active || !sameAnchorAndRule) &&
                (!due.isAfter(LocalDateTime.now()) || dueLocal == initialDue) -> NEW_DEADLINE_REQUIRED
            requiresFuture && !due.isAfter(LocalDateTime.now()) -> "Выберите будущую дату и время"
            else -> when (item.scheduleIssue()) {
                null -> null
                ScheduleIssue.INVALID_INTERVAL -> "Укажите интервал от 1 до 24 часов"
                ScheduleIssue.INVALID_WEEKDAYS -> "Выберите хотя бы один день недели"
                ScheduleIssue.INVALID_QUIET_HOURS -> "Начало и конец тихих часов должны различаться"
                ScheduleIssue.NO_ALLOWED_HOURLY_SLOT -> "Тихие часы исключают все срабатывания. Измените интервал или тихие часы."
                else -> "Проверьте параметры расписания"
            }
        }
        if (error != null) return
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
        Column(Modifier.fillMaxSize().padding(insets)) {
            HubHeader(if (initial == null) "Новое напоминание" else "Редактирование", onBack = ::requestClose)
            Column(
                Modifier.fillMaxWidth().imePadding().verticalScroll(rememberScrollState())
                    .padding(horizontal = HubSpacing.page, vertical = HubSpacing.gap),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                HubCard(Modifier.fillMaxWidth(), bordered = true) {
                    Column(
                        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalArrangement = Arrangement.spacedBy(7.dp)
                    ) {
                        Text("Название", style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                        BasicTextField(
                            value = title,
                            onValueChange = { if (it.length <= 120) { title = it; error = null } },
                            enabled = !saving,
                            singleLine = true,
                            textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface),
                            cursorBrush = SolidColor(colors.primary),
                            keyboardOptions = KeyboardOptions(
                                capitalization = KeyboardCapitalization.Sentences,
                                imeAction = ImeAction.Done
                            ),
                            keyboardActions = KeyboardActions(onDone = { focus.clearFocus() }),
                            modifier = Modifier.fillMaxWidth().heightIn(min = 28.dp).testTag("reminder-title")
                                .semantics { contentDescription = "Название" },
                            decorationBox = { field ->
                                Box(contentAlignment = Alignment.CenterStart) {
                                    if (title.isEmpty()) {
                                        Text("Введите название", color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodyLarge)
                                    }
                                    field()
                                }
                            }
                        )
                    }
                }

                HubCard(Modifier.fillMaxWidth()) {
                    Column {
                        HubPreferenceRow(
                            HubIcon.CALENDAR, "Дата",
                            due.format(if (due.year == LocalDateTime.now().year) dayMonth else dayMonthYear),
                            enabled = !saving,
                            onClick = { focus.clearFocus(); dateDialogOpen = true },
                            modifier = Modifier.testTag("setting-Дата")
                        )
                        HubDivider()
                        HubPreferenceRow(
                            HubIcon.CLOCK, "Время", due.format(hoursMinutes),
                            enabled = !saving,
                            onClick = { focus.clearFocus(); timeDialogOpen = true },
                            modifier = Modifier.testTag("setting-Время")
                        )
                        HubDivider()
                        Box {
                            HubPreferenceRow(
                                HubIcon.REPEAT, "Повтор", repeat.title,
                                enabled = !saving,
                                onClick = { focus.clearFocus(); dropdownOpen = true }
                            )
                            DropdownMenu(expanded = dropdownOpen, onDismissRequest = { dropdownOpen = false }) {
                                RepeatRule.entries.forEach { rule ->
                                    DropdownMenuItem(
                                        text = { Text(rule.title) },
                                        onClick = { repeatKey = rule.key; dropdownOpen = false; error = null }
                                    )
                                }
                            }
                        }
                        if (repeat == RepeatRule.CUSTOM_WEEKDAYS) {
                            HubDivider()
                            Column(Modifier.padding(horizontal = HubSpacing.card, vertical = 8.dp)) {
                                Text("Дни недели", style = MaterialTheme.typography.bodyMedium)
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    weekdayLabels.forEachIndexed { index, label ->
                                        val bit = 1 shl index
                                        FilterChip(
                                            selected = (weekdays and bit) != 0,
                                            enabled = !saving,
                                            onClick = { weekdays = weekdays xor bit; error = null },
                                            label = { Text(label) },
                                            modifier = Modifier.semantics { contentDescription = weekdayNames[index] }
                                        )
                                    }
                                }
                            }
                        }
                        if (repeat == RepeatRule.HOURLY) {
                            HubDivider()
                            OutlinedTextField(
                                enabled = !saving,
                                value = hourlyText,
                                onValueChange = {
                                    if (it.length <= 2 && it.all(Char::isDigit)) {
                                        hourlyText = it
                                        error = null
                                    }
                                },
                                label = { Text("Интервал (от 1 до 24 часов)") },
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                modifier = Modifier.fillMaxWidth().padding(horizontal = HubSpacing.card, vertical = 8.dp),
                                singleLine = true
                            )
                            HubDivider()
                            Row(
                                Modifier.fillMaxWidth().heightIn(min = 62.dp).padding(horizontal = HubSpacing.card),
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
                                HubPreferenceRow(
                                    HubIcon.CLOCK, "Начало тихих часов", quietHourLabel(quietStart),
                                    enabled = !saving, onClick = { focus.clearFocus(); quietPicker = "start" }
                                )
                                HubDivider()
                                HubPreferenceRow(
                                    HubIcon.CLOCK, "Конец тихих часов", quietHourLabel(quietEnd),
                                    enabled = !saving, onClick = { focus.clearFocus(); quietPicker = "end" }
                                )
                            }
                        }
                    }
                }

                HubCard(Modifier.fillMaxWidth()) {
                    Column {
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 62.dp).padding(horizontal = 16.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("Активно", modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                            HubSwitch(active, { active = it; error = null }, Modifier.semantics { contentDescription = "Активно" }, enabled = !saving)
                        }
                        if (completed) {
                            Text("Для нового запуска назначьте дату и время в будущем.", Modifier.padding(horizontal = HubSpacing.card, vertical = 8.dp),
                                style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                        } else if (repeat == RepeatRule.ONCE && initial?.lastHandledLocal != null &&
                            initial.repeat == repeat.key && dueLocal == initial.dueLocal
                        ) {
                            Text(
                                "Уведомление уже доставлено на этом устройстве.",
                                Modifier.padding(start = HubSpacing.card, end = HubSpacing.card, bottom = 12.dp),
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.onSurfaceVariant
                            )
                        }
                    }
                }
                error?.let { Text(it, color = colors.error, style = MaterialTheme.typography.bodyMedium) }
                HubActionButton(
                    label = if (saving) "Сохранение…" else "Сохранить",
                    onClick = ::save,
                    modifier = Modifier.fillMaxWidth().padding(top = 14.dp, bottom = 12.dp),
                    enabled = !saving,
                    shape = RoundedCornerShape(28.dp)
                )
            }
        }
    }

    if (dateDialogOpen) {
        ReminderDateDialog(
            initial = due,
            onDismiss = { dateDialogOpen = false },
            onConfirm = { picked ->
                dueLocal = ReminderDates.formatStorage(picked)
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
