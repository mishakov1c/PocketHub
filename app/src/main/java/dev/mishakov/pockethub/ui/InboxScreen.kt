package dev.mishakov.pockethub.ui

import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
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
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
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

@Composable
internal fun InboxPage(
    rows: List<ReminderEntity>, repository: ReminderRepository, series: ReminderSeriesActions,
    allowed: Boolean, modifier: Modifier = Modifier
) {
    val scope = rememberCoroutineScope()
    val state = rememberLazyListState()
    var title by rememberSaveable { mutableStateOf("") }
    var submitId by rememberSaveable { mutableStateOf(UUID.randomUUID().toString()) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    fun submit() {
        if (busy || !allowed || title.isBlank()) return
        if (title.trim().length > 200) { error = "Название должно содержать не более 200 символов"; return }
        busy = true
        val text = title; val id = submitId
        scope.launch {
            try {
                withContext(Dispatchers.IO) { repository.createInbox(text, id) }
                title = ""; submitId = UUID.randomUUID().toString(); error = null
                focus.requestFocus(); keyboard?.show()
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (blocked: ReminderChangeBlocked) { error = blocked.reason }
            catch (_: Exception) { error = "Не удалось сохранить дело. Повторите попытку." }
            finally { busy = false }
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
        LazyColumn(Modifier.fillMaxSize().testTag("inbox-list"), state = state) {
            if (rows.isEmpty()) item { Text("Нет дел без срока. Добавьте первое дело.", Modifier.padding(16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant) }
            inboxRows(rows, rows, state, allowed, repository, series)
        }
    }
}

internal fun LazyListScope.inboxRows(
    shown: List<ReminderEntity>, all: List<ReminderEntity>, state: LazyListState,
    allowed: Boolean, repository: ReminderRepository, series: ReminderSeriesActions
) {
    items(shown, key = { "inbox-${it.id}" }) { row ->
        val scope = rememberCoroutineScope()
        var menu by remember { mutableStateOf(false) }
        var scheduling by remember { mutableStateOf(false) }
        var editing by remember { mutableStateOf(false) }
        var custom by remember { mutableStateOf(false) }
        var desired by remember(row.id) { mutableStateOf(row.title) }
        val index = all.indexOfFirst { it.id == row.id }
        val reorderEnabled = allowed && shown.size == all.size
        fun move(toId: String) { if (reorderEnabled) series.inboxChange { repository.reorderInbox(all, row.id, toId) } }
        val currentRows by rememberUpdatedState(all)
        val currentMove by rememberUpdatedState(::move)
        val moveBy: (Int) -> Unit = { delta -> all.getOrNull(index + delta)?.let { move(it.id) } }
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("inbox-row-${row.id}")
            .semantics { customActions = buildList {
                if (reorderEnabled && index > 0) add(CustomAccessibilityAction("Выше") { moveBy(-1); true })
                if (reorderEnabled && index < all.lastIndex) add(CustomAccessibilityAction("Ниже") { moveBy(1); true })
            } }, verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(48.dp).then(if (reorderEnabled) Modifier.pointerInput(row.id, all.map { it.id }) {
                var y = 0f; var target = row.id; var start = emptyList<ReminderEntity>()
                detectDragGesturesAfterLongPress(onDragStart = {
                    start = currentRows; target = row.id
                    y = (state.layoutInfo.visibleItemsInfo.firstOrNull { it.key == "inbox-${row.id}" }?.offset ?: 0).toFloat() + it.y
                }, onDragEnd = { if (start == currentRows && target != row.id) currentMove(target) },
                    onDragCancel = { target = row.id }) { change, delta ->
                    change.consume(); y += delta.y
                    val layout = state.layoutInfo
                    val edge = 48.dp.toPx()
                    if (y < layout.viewportStartOffset + edge) scope.launch { state.scrollBy(-edge / 2); y -= edge / 2 }
                    else if (y > layout.viewportEndOffset - edge) scope.launch { state.scrollBy(edge / 2); y += edge / 2 }
                    layout.visibleItemsInfo.firstOrNull { y >= it.offset && y < it.offset + it.size && it.key.toString().startsWith("inbox-") }
                        ?.let { target = it.key.toString().removePrefix("inbox-") }
                }
            } else Modifier), contentAlignment = Alignment.Center) { OutlineIcon(HubIcon.DRAG, "Порядок", size = 16.dp, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            Text(row.title, Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
            IconButton(onClick = { series.inboxChange { repository.finishInbox(row) } }, enabled = allowed) { OutlineIcon(HubIcon.CHECK, "Выполнить", size = 20.dp) }
            Box {
                IconButton(onClick = { scheduling = true }, enabled = allowed) { OutlineIcon(HubIcon.CALENDAR, "Назначить срок", size = 20.dp) }
                DropdownMenu(expanded = scheduling, onDismissRequest = { scheduling = false }) {
                    val now = rememberReminderTime().toLocalDateTime()
                    val today = creationTime(now, now.toLocalDate())?.takeIf { inboxDeadlineProblem(it, now) == null }
                    val tomorrow = creationTime(now, now.toLocalDate().plusDays(1))?.takeIf { inboxDeadlineProblem(it, now) == null }
                    today?.let { DropdownMenuItem(text = { Text("Сегодня, ${it.format(deadlineFormat)}") }, onClick = { scheduling = false; series.inboxChange(row.id) { repository.scheduleInbox(row, it) } }) }
                    tomorrow?.let { DropdownMenuItem(text = { Text("Завтра, ${it.format(deadlineFormat)}") }, onClick = { scheduling = false; series.inboxChange(row.id) { repository.scheduleInbox(row, it) } }) }
                    DropdownMenuItem(text = { Text("Выбрать дату и время…") }, onClick = { scheduling = false; custom = true })
                }
            }
            Box {
                IconButton(onClick = { menu = true }, enabled = allowed) { OutlineIcon(HubIcon.MORE_VERTICAL, "Действия", size = 19.dp) }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(text = { Text("Изменить название") }, onClick = { menu = false; desired = row.title; editing = true })
                    if (reorderEnabled && index > 0) DropdownMenuItem(text = { Text("Выше") }, onClick = { menu = false; moveBy(-1) })
                    if (reorderEnabled && index < all.lastIndex) DropdownMenuItem(text = { Text("Ниже") }, onClick = { menu = false; moveBy(1) })
                    HorizontalDivider()
                    DropdownMenuItem(text = { Text("Удалить", color = MaterialTheme.colorScheme.error) }, onClick = { menu = false; series.requestDelete(row) })
                }
            }
        }
        if (editing) AlertDialog(onDismissRequest = { editing = false }, title = { Text("Название дела") },
            text = { OutlinedTextField(desired, { desired = it }, singleLine = false, label = { Text("Название") }) },
            confirmButton = { TextButton(onClick = { editing = false; series.inboxChange { repository.renameInbox(row, desired) } }, enabled = desired.isNotBlank() && desired.length <= 200) { Text("Сохранить") } },
            dismissButton = { TextButton(onClick = { editing = false }) { Text("Отмена") } })
        if (custom) {
            val initial = remember { creationTime(LocalDateTime.now())!! }
            var date by remember { mutableStateOf(initial.toLocalDate()) }
            ReminderTimeDialog(initialHour = initial.hour, initialMinute = initial.minute, title = "Назначить срок",
                dateControls = { MoveDateControls(date, LocalDateTime.now().toLocalDate()) { date = it } },
                validate = { hour, minute -> inboxDeadlineProblem(date.atTime(hour, minute), LocalDateTime.now()) },
                onDismiss = { custom = false }, onConfirm = { hour, minute -> custom = false; series.inboxChange(row.id) { repository.scheduleInbox(row, date.atTime(hour, minute)) } })
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .35f))
    }
}
