package dev.mishakov.pockethub.ui

import android.app.DatePickerDialog
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.mishakov.pockethub.ui.theme.HubSpacing
import dev.mishakov.pockethub.ui.theme.OutlineIcon
import dev.mishakov.pockethub.ui.theme.HubIcon
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlin.math.abs

private val editorDate = DateTimeFormatter.ofPattern("d MMMM yyyy", Locale.forLanguageTag("ru-RU"))

/** Date picker with «сегодня / завтра / календарь» quick choices. */
@Composable
internal fun ReminderDateDialog(
    initial: LocalDateTime,
    onDismiss: () -> Unit,
    onConfirm: (LocalDateTime) -> Unit
) {
    val context = LocalContext.current
    var picked by remember { mutableStateOf<LocalDate>(initial.toLocalDate()) }
    var calendarOpen by remember { mutableStateOf(false) }
    if (calendarOpen) {
        DisposableEffect(context) {
            val dialog = DatePickerDialog(
                context,
                { _, year, month, day -> onConfirm(LocalDate.of(year, month + 1, day).atTime(initial.hour, initial.minute)) },
                picked.year, picked.monthValue - 1, picked.dayOfMonth
            )
            dialog.setOnDismissListener { calendarOpen = false }
            dialog.show()
            onDispose {
                dialog.setOnDismissListener(null)
                dialog.dismiss()
            }
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Дата") },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(HubSpacing.gap)
            ) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = { picked = LocalDate.now() },
                        colors = androidx.compose.material3.ButtonDefaults.outlinedButtonColors(
                            containerColor = if (picked == LocalDate.now())
                                MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)
                            else MaterialTheme.colorScheme.surface
                        ),
                        modifier = Modifier.testTag("date-today")
                    ) { Text("Сегодня") }
                    OutlinedButton(
                        onClick = { picked = LocalDate.now().plusDays(1) },
                        colors = androidx.compose.material3.ButtonDefaults.outlinedButtonColors(
                            containerColor = if (picked == LocalDate.now().plusDays(1))
                                MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)
                            else MaterialTheme.colorScheme.surface
                        ),
                        modifier = Modifier.testTag("date-tomorrow")
                    ) { Text("Завтра") }
                    OutlinedButton(
                        onClick = { calendarOpen = true },
                        modifier = Modifier.testTag("date-calendar")
                    ) { Text("Календарь…") }
                }
                Text(
                    picked.format(editorDate),
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.fillMaxWidth().testTag("picked-date"),
                    textAlign = TextAlign.Center
                )
            }
        },
        confirmButton = { TextButton(onClick = { onConfirm(picked.atTime(initial.hour, initial.minute)) }) { Text("Готово") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Отмена") } }
    )
}

@Composable
internal fun MoveDateControls(picked: LocalDate, today: LocalDate, onPick: (LocalDate) -> Unit) {
    val context = LocalContext.current
    var calendarOpen by remember { mutableStateOf(false) }
    if (calendarOpen) DisposableEffect(context) {
        val dialog = DatePickerDialog(context, { _, year, month, day ->
            onPick(LocalDate.of(year, month + 1, day))
        }, picked.year, picked.monthValue - 1, picked.dayOfMonth)
        dialog.setOnDismissListener { calendarOpen = false }
        dialog.show()
        onDispose {
            dialog.setOnDismissListener(null)
            dialog.dismiss()
        }
    }
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
        FilterChip(selected = picked == today, onClick = { onPick(today) },
            label = { Text("Сегодня") }, modifier = Modifier.testTag("date-today"))
        val tomorrow = today.plusDays(1)
        FilterChip(selected = picked == tomorrow, onClick = { onPick(tomorrow) },
            label = { Text("Завтра") }, modifier = Modifier.testTag("date-tomorrow"))
        IconButton(onClick = { calendarOpen = true }, modifier = Modifier.testTag("date-calendar")) {
            OutlineIcon(HubIcon.CALENDAR_CLOCK, "Открыть календарь", color = MaterialTheme.colorScheme.primary)
        }
    }
    Text(picked.format(editorDate), style = MaterialTheme.typography.titleMedium,
        modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp).testTag("picked-date"),
        textAlign = TextAlign.Center)
}

/** 24-hour picker: scrollable hour and minute columns plus tap-to-type manual entry. */
@Composable
internal fun ReminderTimeDialog(
    initialHour: Int,
    initialMinute: Int,
    hoursOnly: Boolean = false,
    title: String = "Время",
    dateControls: (@Composable () -> Unit)? = null,
    validate: ((Int, Int) -> String?)? = null,
    onDismiss: () -> Unit,
    onConfirm: (Int, Int) -> Unit
) {
    var hour by remember { mutableStateOf(initialHour.coerceIn(0, 23)) }
    var minute by remember { mutableStateOf(initialMinute.coerceIn(0, 59)) }
    var manual by remember { mutableStateOf(false) }
    var hourText by remember { mutableStateOf(initialHour.coerceIn(0, 23).toString()) }
    var minuteText by remember { mutableStateOf(initialMinute.coerceIn(0, 59).toString().padStart(2, '0')) }
    val typedHour = hourText.toIntOrNull()
    val typedMinute = if (hoursOnly) 0 else minuteText.toIntOrNull()
    val validManual = typedHour in 0..23 && typedMinute in 0..59
    val problem = if (!manual) validate?.invoke(hour, minute)
        else if (validManual && typedHour != null && typedMinute != null) validate?.invoke(typedHour, typedMinute)
        else null
    val moving = dateControls != null
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(
                modifier = if (moving) Modifier.verticalScroll(rememberScrollState()) else Modifier,
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                dateControls?.invoke()
                if (manual) {
                    Row(
                        if (moving) Modifier.fillMaxWidth() else
                            Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(HubSpacing.gap, Alignment.CenterHorizontally)
                    ) {
                        OutlinedTextField(
                            value = hourText,
                            onValueChange = { if (it.length <= 2 && it.all(Char::isDigit)) hourText = it },
                            label = { Text("Часы") },
                            singleLine = true,
                            isError = typedHour !in 0..23,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.weight(1f).testTag("manual-hour")
                        )
                        if (!hoursOnly) {
                            OutlinedTextField(
                                value = minuteText,
                                onValueChange = { if (it.length <= 2 && it.all(Char::isDigit)) minuteText = it },
                                label = { Text("Минуты") },
                                singleLine = true,
                                isError = typedMinute !in 0..59,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                modifier = Modifier.weight(1f).testTag("manual-minute")
                            )
                        }
                    }
                } else {
                    Row(
                        if (moving) Modifier.fillMaxWidth() else Modifier.fillMaxWidth().weight(1f, fill = false),
                        horizontalArrangement = Arrangement.spacedBy(HubSpacing.card, Alignment.CenterHorizontally)
                    ) {
                        WheelColumn("hour-wheel", 24, hour, Modifier.weight(1f)) { hour = it }
                        if (!hoursOnly) {
                            Text(":", style = MaterialTheme.typography.headlineMedium,
                                modifier = if (moving) Modifier.align(Alignment.CenterVertically) else Modifier)
                            WheelColumn("minute-wheel", 60, minute, Modifier.weight(1f)) { minute = it }
                        }
                    }
                }
                if (problem != null) Text(problem, color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(top = 6.dp).testTag("move-error"))
                if (manual && !validManual) {
                    Text(if (hoursOnly) "Укажите час от 0 до 23" else "Укажите время от 00:00 до 23:59",
                        color = MaterialTheme.colorScheme.error)
                }
                TextButton(onClick = {
                    if (manual) {
                        if (validManual && typedHour != null && typedMinute != null) {
                            hour = typedHour
                            minute = typedMinute
                        }
                    } else {
                        hourText = "%02d".format(hour)
                        minuteText = "%02d".format(minute)
                    }
                    manual = !manual
                }, Modifier.testTag("time-manual-toggle"), enabled = !manual || validManual) {
                    Text(if (manual) "Прокруткой" else "Ввести вручную")
                }
            }
        },
        confirmButton = {
            TextButton(
                modifier = if (moving) Modifier.testTag("move-save") else Modifier,
                enabled = (!manual || validManual) && problem == null,
                onClick = {
                    if (!manual) onConfirm(hour, minute)
                    else if (validManual && typedHour != null && typedMinute != null) onConfirm(typedHour, typedMinute)
                }
            ) { Text(if (moving) "Перенести" else "Готово") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Отмена") } }
    )
}

/** A compact scroll wheel: the middle row is the selection, tapping a row scrolls to it. */
@Composable
private fun WheelColumn(
    tag: String,
    count: Int,
    initial: Int,
    modifier: Modifier,
    onSelect: (Int) -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    // The wheel's value is an item identity, never a pixel count. In a
    // compact dialog Android may transfer keyboard focus when it opens;
    // allowing every individual item to take that focus can scroll the
    // wheel to a different value before the user has chosen anything.
    var selected by remember { mutableIntStateOf(initial.coerceIn(0, count - 1)) }
    val list = rememberLazyListState(initialFirstVisibleItemIndex = selected)
    val latestSelect by rememberUpdatedState(onSelect)
    val wheelHeight = if (LocalConfiguration.current.screenHeightDp < 400) 132.dp else 176.dp
    BoxWithConstraints(
        modifier.height(wheelHeight)
            .background(colors.surfaceVariant.copy(alpha = 0.45f), MaterialTheme.shapes.medium)
            .testTag(tag)
            .semantics {
                contentDescription = if (tag == "hour-wheel") "Часы" else "Минуты"
                stateDescription = "%02d".format(selected)
            }
            .onPreviewKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown) false else {
                    val next = when (event.key) {
                        Key.DirectionUp -> (selected - 1).coerceAtLeast(0)
                        Key.DirectionDown -> (selected + 1).coerceAtMost(count - 1)
                        else -> null
                    }
                    if (next == null) false else {
                        scope.launch { list.animateScrollToItem(next) }
                        true
                    }
                }
            }
            .focusable()
    ) {
        val itemHeight = minOf(44.dp, maxHeight).coerceAtLeast(1.dp)
        val edge = (maxHeight - itemHeight) / 2
        LaunchedEffect(list, count) {
            snapshotFlow { list.layoutInfo.visibleItemsInfo.isNotEmpty() }.first { it }
            list.scrollToItem(selected)
            snapshotFlow {
                val info = list.layoutInfo
                val center = (info.viewportStartOffset + info.viewportEndOffset) / 2f
                val closest = info.visibleItemsInfo.minByOrNull { abs(it.offset + it.size / 2f - center) }
                closest?.index?.let { Triple(it, list.firstVisibleItemScrollOffset, list.isScrollInProgress) }
            }.collect { measurement ->
                val (value, offset, moving) = measurement ?: return@collect
                if (value != selected) {
                    selected = value
                    latestSelect(value)
                }
                if (!moving && (list.firstVisibleItemIndex != value || offset != 0)) list.scrollToItem(value)
            }
        }
        LazyColumn(
            modifier = Modifier.fillMaxWidth(),
            state = list,
            contentPadding = PaddingValues(vertical = edge)
        ) {
            items(count, key = { it }) { index ->
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(itemHeight)
                        .testTag("$tag-item-$index")
                        .semantics { this.selected = index == selected }
                        .focusProperties { canFocus = false }
                        .clickable {
                            scope.launch { list.animateScrollToItem(index) }
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        "%02d".format(index),
                        fontSize = 22.sp,
                        lineHeight = 24.sp,
                        fontWeight = if (index == selected) FontWeight.SemiBold else FontWeight.Normal,
                        color = if (index == selected) colors.onSurface else colors.onSurfaceVariant
                    )
                }
            }
        }
        // Selection band on top of the middle row.
        Box(
            Modifier
                .align(Alignment.Center)
                .fillMaxWidth()
                .height(itemHeight)
                .background(colors.primary.copy(alpha = 0.12f))
        )
    }
}
