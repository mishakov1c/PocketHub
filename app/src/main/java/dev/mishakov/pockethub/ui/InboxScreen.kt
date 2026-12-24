package dev.mishakov.pockethub.ui

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitLongPressOrCancellation
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.zIndex
import androidx.compose.ui.unit.IntOffset
import kotlinx.coroutines.delay
import kotlin.math.roundToInt
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.mishakov.pockethub.data.ReminderEntity
import dev.mishakov.pockethub.data.ReminderRepository
import dev.mishakov.pockethub.data.ReminderChangeBlocked
import dev.mishakov.pockethub.ui.theme.*
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import androidx.compose.foundation.gestures.scrollBy

internal const val INBOX_GATE_MESSAGE = "Сначала подготовьте все устройства в настройках синхронизации."
private val deadlineFormat = DateTimeFormatter.ofPattern("dd.MM, HH:mm")
internal fun inboxDeadlineProblem(time: LocalDateTime, now: LocalDateTime): String? = when {
    time <= now -> "Выберите будущую дату и время"
    ZoneId.systemDefault().rules.getValidOffsets(time).size != 1 -> "Выберите однозначное местное время"
    else -> null
}

internal class InboxDragState {
    var id by mutableStateOf<String?>(null)
    var target by mutableStateOf<String?>(null)
    var offset by mutableFloatStateOf(0f)
    fun stop() { id = null; target = null; offset = 0f }
}

/** The list, not a lazy row, owns the gesture, so edge scrolling can continue
 * after the dragged row leaves the viewport. The model is committed only once. */
@Composable
internal fun Modifier.inboxReorderGesture(
    list: LazyListState, rows: List<ReminderEntity>, allowed: Boolean,
    controller: InboxDragState, repository: ReminderRepository, series: ReminderSeriesActions
): Modifier {
    val scope = rememberCoroutineScope()
    val latest by rememberUpdatedState(rows)
    if (!allowed || rows.size < 2) return this
    return pointerInput(list, rows.map { it.id }, allowed) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            if (down.position.x > 56.dp.toPx()) return@awaitEachGesture
            val layout = list.layoutInfo
            var y = down.position.y - layout.beforeContentPadding
            val initial = layout.visibleItemsInfo.firstOrNull { it.key.toString().startsWith("inbox-") && y >= it.offset && y < it.offset + it.size }
                ?: return@awaitEachGesture
            val sourceId = initial.key.toString().removePrefix("inbox-")
            val long = awaitLongPressOrCancellation(down.id) ?: return@awaitEachGesture
            long.consume()
            val start = latest
            if (start.none { it.id == sourceId }) return@awaitEachGesture
            controller.id = sourceId; controller.target = sourceId
            val touchY = y - initial.offset
            val edge = 48.dp.toPx()
            fun track() {
                val visible = list.layoutInfo.visibleItemsInfo
                visible.firstOrNull { it.key.toString().startsWith("inbox-") && y >= it.offset && y < it.offset + it.size }
                    ?.let { controller.target = it.key.toString().removePrefix("inbox-") }
                visible.firstOrNull { it.key == "inbox-$sourceId" }?.let { controller.offset = y - touchY - it.offset }
            }
            val edgeJob = scope.launch {
                while (controller.id == sourceId && start == latest) {
                    val viewport = list.layoutInfo
                    val step = when {
                        y < viewport.viewportStartOffset + edge -> -edge / 5f
                        y > viewport.viewportEndOffset - edge -> edge / 5f
                        else -> 0f
                    }
                    if (step != 0f) { list.scrollBy(step); track() }
                    delay(24)
                }
            }
            try {
                // Once a real grip long-press has selected reorder mode,
                // take this pointer before the inner LazyColumn scrollable.
                // A Main-pass drag can be stolen by vertical scrolling even
                // after long press, leaving the rank unchanged on release.
                var completed = false
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val change = event.changes.firstOrNull { it.id == long.id } ?: break
                    // Compose dispatches system cancellation as consumed
                    // pointer changes. A cancelled gesture never commits rank.
                    if (change.isConsumed || event.changes.any { it.id != long.id && it.pressed }) break
                    y = change.position.y - list.layoutInfo.beforeContentPadding
                    track()
                    change.consume()
                    if (!change.pressed) {
                        completed = change.previousPressed
                        break
                    }
                }
                val target = controller.target
                if (completed && target != null && target != sourceId && start == latest) {
                    series.inboxChange { repository.reorderInbox(start, sourceId, target) }
                }
            } finally { edgeJob.cancel(); controller.stop() }
        }
    }
}

@Composable
internal fun InboxPage(
    rows: List<ReminderEntity>, repository: ReminderRepository, series: ReminderSeriesActions,
    allowed: Boolean, modifier: Modifier = Modifier
) {
    val scope = rememberCoroutineScope()
    val state = rememberLazyListState()
    val drag = remember { InboxDragState() }
    var title by rememberSaveable { mutableStateOf("") }
    var submitId by rememberSaveable { mutableStateOf(UUID.randomUUID().toString()) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    fun submit() {
        if (busy || !allowed || title.isBlank()) return
        busy = true
        val text = title; val id = submitId
        scope.launch {
            var saved = false
            try {
                withContext(Dispatchers.IO) { repository.createInbox(text, id) }
                title = ""; submitId = UUID.randomUUID().toString(); error = null
                saved = true
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (blocked: ReminderChangeBlocked) { error = blocked.reason }
            catch (_: Exception) { error = "Не удалось сохранить дело. Повторите попытку." }
            finally { busy = false }
            if (saved) {
                // End the read-only save state before reopening the IME;
                // a focus request made while read-only can otherwise be ignored.
                withFrameNanos { }
                focus.requestFocus(); keyboard?.show()
            }
        }
    }
    Column(modifier.fillMaxSize().imePadding().padding(horizontal = 8.dp)) {
        Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(title, { title = it; error = null }, Modifier.weight(1f).focusRequester(focus).testTag("inbox-title"),
                enabled = allowed, readOnly = busy, singleLine = true,
                placeholder = { Text("Название нового дела…") },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { submit() }), shape = MaterialTheme.shapes.medium)
            IconButton(onClick = { submit() }, enabled = allowed && !busy && title.isNotBlank(), modifier = Modifier.testTag("inbox-add")) {
                OutlineIcon(HubIcon.ADD, "Добавить дело", size = 21.dp)
            }
        }
        if (!allowed) Text(INBOX_GATE_MESSAGE, Modifier.padding(8.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
        error?.let { Text(it, Modifier.padding(8.dp), color = MaterialTheme.colorScheme.error) }
        LazyColumn(Modifier.fillMaxSize().testTag("inbox-list").inboxReorderGesture(state, rows, allowed, drag, repository, series), state = state) {
            if (rows.isEmpty()) item { Text("Нет дел без срока. Добавьте первое дело.", Modifier.padding(16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant) }
            inboxRows(rows, rows, allowed, repository, series, drag)
        }
    }
}

internal fun LazyListScope.inboxRows(
    shown: List<ReminderEntity>, all: List<ReminderEntity>,
    allowed: Boolean, repository: ReminderRepository, series: ReminderSeriesActions, drag: InboxDragState
) {
    items(shown, key = { "inbox-${it.id}" }) { row ->
        var menu by remember { mutableStateOf(false) }
        var scheduling by remember { mutableStateOf(false) }
        var editing by remember { mutableStateOf(false) }
        var custom by remember { mutableStateOf(false) }
        var desired by remember(row.id) { mutableStateOf(row.title) }
        var menuBase by remember(row.id) { mutableStateOf(row) }
        var scheduleBase by remember(row.id) { mutableStateOf(row) }
        val dragging = drag.id == row.id
        val dragOffset = if (dragging) drag.offset else 0f
        val index = all.indexOfFirst { it.id == row.id }
        val reorderEnabled = allowed && shown.size == all.size
        fun move(toId: String) { if (reorderEnabled) series.inboxChange { repository.reorderInbox(all, row.id, toId) } }
        val moveBy: (Int) -> Unit = { delta -> all.getOrNull(index + delta)?.let { move(it.id) } }
        Row(Modifier.fillMaxWidth().zIndex(if (dragging) 1f else 0f).offset { IntOffset(0, dragOffset.roundToInt()) }.heightIn(min = 48.dp).background(if (drag.target == row.id && !dragging) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface).testTag("inbox-row-${row.id}")
            .semantics {
                if (dragging) stateDescription = "Перемещение"
                else if (drag.target == row.id) stateDescription = "Место перемещения"
                customActions = buildList {
                if (reorderEnabled && index > 0) add(CustomAccessibilityAction("Выше") { moveBy(-1); true })
                if (reorderEnabled && index < all.lastIndex) add(CustomAccessibilityAction("Ниже") { moveBy(1); true })
            } }, verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(48.dp).testTag("inbox-grip-${row.id}"), contentAlignment = Alignment.Center) {
                OutlineIcon(HubIcon.DRAG, "Порядок", size = 16.dp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Text(row.title, Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
            IconButton(onClick = { series.inboxChange { repository.finishInbox(row) } }, enabled = allowed) { OutlineIcon(HubIcon.CHECK, "Выполнить", size = 20.dp) }
            Box {
                IconButton(onClick = { scheduleBase = row; scheduling = true }, enabled = allowed) { OutlineIcon(HubIcon.CALENDAR, "Назначить срок", size = 20.dp) }
                DropdownMenu(expanded = scheduling, onDismissRequest = { scheduling = false }) {
                    val now = rememberReminderTime().toLocalDateTime()
                    val today = creationTime(now, now.toLocalDate())?.takeIf { inboxDeadlineProblem(it, now) == null }
                    val tomorrow = creationTime(now, now.toLocalDate().plusDays(1))?.takeIf { inboxDeadlineProblem(it, now) == null }
                    today?.let { DropdownMenuItem(text = { Text("Сегодня, ${it.format(deadlineFormat)}") }, onClick = { scheduling = false; series.inboxChange(row.id) { repository.scheduleInbox(scheduleBase, it) } }) }
                    tomorrow?.let { DropdownMenuItem(text = { Text("Завтра, ${it.format(deadlineFormat)}") }, onClick = { scheduling = false; series.inboxChange(row.id) { repository.scheduleInbox(scheduleBase, it) } }) }
                    DropdownMenuItem(text = { Text("Выбрать дату и время…") }, onClick = { scheduling = false; custom = true })
                }
            }
            Box {
                IconButton(onClick = { menuBase = row; menu = true }, enabled = allowed) { OutlineIcon(HubIcon.MORE_VERTICAL, "Действия", size = 19.dp) }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(text = { Text("Изменить название") }, onClick = { menu = false; desired = menuBase.title; editing = true })
                    if (reorderEnabled && index > 0) DropdownMenuItem(text = { Text("Выше") }, onClick = { menu = false; moveBy(-1) })
                    if (reorderEnabled && index < all.lastIndex) DropdownMenuItem(text = { Text("Ниже") }, onClick = { menu = false; moveBy(1) })
                    HorizontalDivider()
                    DropdownMenuItem(text = { Text("Удалить", color = MaterialTheme.colorScheme.error) }, onClick = { menu = false; series.requestDelete(menuBase) })
                }
            }
        }
        if (editing) AlertDialog(onDismissRequest = { editing = false }, title = { Text("Название дела") },
            text = { OutlinedTextField(desired, { desired = it }, modifier = Modifier.testTag("inbox-rename-field"), singleLine = false, label = { Text("Название") }) },
            confirmButton = { TextButton(onClick = { editing = false; series.inboxChange { repository.renameInbox(menuBase, desired) } }, enabled = desired.isNotBlank()) { Text("Сохранить") } },
            dismissButton = { TextButton(onClick = { editing = false }) { Text("Отмена") } })
        if (custom) {
            val initial = remember { creationTime(LocalDateTime.now())!! }
            var date by remember { mutableStateOf(initial.toLocalDate()) }
            ReminderTimeDialog(initialHour = initial.hour, initialMinute = initial.minute, title = "Назначить срок",
                dateControls = { MoveDateControls(date, LocalDateTime.now().toLocalDate()) { date = it } },
                validate = { hour, minute -> inboxDeadlineProblem(date.atTime(hour, minute), LocalDateTime.now()) },
                onDismiss = { custom = false }, onConfirm = { hour, minute -> custom = false; series.inboxChange(row.id) { repository.scheduleInbox(scheduleBase, date.atTime(hour, minute)) } })
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .35f))
    }
}
