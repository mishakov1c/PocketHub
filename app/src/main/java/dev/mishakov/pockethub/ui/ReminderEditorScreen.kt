package dev.mishakov.pockethub.ui

import android.app.DatePickerDialog
import android.app.TimePickerDialog
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import dev.mishakov.pockethub.data.ReminderEntity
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

@Composable
internal fun ReminderEditorScreen(
    initial: ReminderEntity?,
    onClose: () -> Unit,
    onSave: suspend (ReminderEntity, Boolean) -> Unit
) {
    val context = LocalContext.current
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
    val initialActive by rememberSaveable(initial?.id) { mutableStateOf(initial?.active ?: true) }
    val id by rememberSaveable(initial?.id) { mutableStateOf(initial?.id ?: UUID.randomUUID().toString()) }

    var title by rememberSaveable(initial?.id) { mutableStateOf(initialTitle) }
    var dueLocal by rememberSaveable(initial?.id) { mutableStateOf(initialDue) }
    var repeatKey by rememberSaveable(initial?.id) { mutableStateOf(initialRepeat) }
    var hourlyText by rememberSaveable(initial?.id) { mutableStateOf(initialHours) }
    var active by rememberSaveable(initial?.id) { mutableStateOf(initialActive) }
    var confirmDiscard by rememberSaveable(initial?.id) { mutableStateOf(false) }
    var dropdownOpen by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var error by rememberSaveable { mutableStateOf<String?>(null) }

    val due = checkNotNull(ReminderDates.parseStorage(dueLocal))
    val repeat = RepeatRule.fromKey(repeatKey)
    val dirty = title != initialTitle || dueLocal != initialDue || repeatKey != initialRepeat ||
        (repeat == RepeatRule.HOURLY && hourlyText != initialHours) || active != initialActive

    fun requestClose() {
        if (saving) return
        if (dirty) confirmDiscard = true else onClose()
    }
    BackHandler { requestClose() }

    fun save() {
        val normalizedTitle = title.trim()
        val hours = if (repeat == RepeatRule.HOURLY) hourlyText.toIntOrNull() else null
        val scheduleChanged = initial == null ||
            dueLocal != initial.dueLocal || repeat.key != initial.repeat || hours != initial.hourInterval
        error = when {
            normalizedTitle.isEmpty() -> "Введите название"
            repeat == RepeatRule.HOURLY && (hours == null || hours !in 1..24) ->
                "Укажите интервал от 1 до 24 часов"
            scheduleChanged && !due.isAfter(LocalDateTime.now()) -> "Выберите будущую дату и время"
            else -> null
        }
        if (error != null) return
        val item = ReminderEntity(
            id = id,
            title = normalizedTitle,
            dueLocal = dueLocal,
            repeat = repeat.key,
            active = active,
            repeatDay = ReminderDates.repeatDay(repeat, due),
            repeatMonth = ReminderDates.repeatMonth(repeat, due),
            hourInterval = hours,
            lastHandledLocal = if (scheduleChanged) null else initial.lastHandledLocal
        )
        saving = true
        scope.launch {
            try {
                onSave(item, active != initialActive)
            } catch (cancelled: CancellationException) {
                throw cancelled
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
                            onClick = {
                                focus.clearFocus()
                                DatePickerDialog(
                                    context,
                                    { _, year, month, day ->
                                        dueLocal = ReminderDates.formatStorage(LocalDateTime.of(year, month + 1, day, due.hour, due.minute))
                                        error = null
                                    },
                                    due.year, due.monthValue - 1, due.dayOfMonth
                                ).show()
                            }
                        )
                        HubDivider()
                        HubPreferenceRow(
                            HubIcon.CLOCK, "Время", due.format(hoursMinutes),
                            enabled = !saving,
                            onClick = {
                                focus.clearFocus()
                                TimePickerDialog(
                                    context,
                                    { _, hour, minute ->
                                        dueLocal = ReminderDates.formatStorage(due.withHour(hour).withMinute(minute))
                                        error = null
                                    },
                                    due.hour, due.minute, true
                                ).show()
                            }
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
                            Text(
                                "Уведомления будут приходить и ночью.",
                                modifier = Modifier.padding(start = HubSpacing.card, end = HubSpacing.card, bottom = 12.dp),
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.onSurfaceVariant
                            )
                        }
                    }
                }

                HubCard(Modifier.fillMaxWidth()) {
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 62.dp).padding(horizontal = 16.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Активно", modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                        HubSwitch(active, { active = it }, Modifier.semantics { contentDescription = "Активно" }, enabled = !saving)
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
