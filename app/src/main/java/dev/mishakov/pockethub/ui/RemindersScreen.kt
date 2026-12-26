package dev.mishakov.pockethub.ui

import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import dev.mishakov.pockethub.ui.home.ReminderAgenda
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import dev.mishakov.pockethub.data.ReminderChangeBlocked
import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.BackHandler
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitHorizontalTouchSlopOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Card
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.mishakov.pockethub.data.requiresFreshDeadline
import dev.mishakov.pockethub.data.ReminderRepository
import dev.mishakov.pockethub.data.isInbox
import dev.mishakov.pockethub.data.hasClosedSlot
import dev.mishakov.pockethub.data.canReturnToInbox
import dev.mishakov.pockethub.data.isScheduled
import dev.mishakov.pockethub.data.SnoozeIntervalStore
import dev.mishakov.pockethub.model.OccurrenceState
import dev.mishakov.pockethub.notifications.ReminderOccurrenceController
import dev.mishakov.pockethub.notifications.ReminderScheduler
import dev.mishakov.pockethub.ui.theme.HubIcon
import dev.mishakov.pockethub.ui.theme.OutlineIcon
import java.time.LocalDate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
fun RemindersScreen(
    repository: ReminderRepository,
    occurrenceController: ReminderOccurrenceController,
    scheduler: ReminderScheduler,
    permissionRevision: Int,
    openReminderId: String?,
    onOpenReminderHandled: () -> Unit,
    reminderAction: ReminderActionRequest?,
    onReminderActionHandled: () -> Unit,
    onBack: () -> Unit
) {
    val rows by repository.reminders.collectAsState(initial = null)
    val reminders = rows.orEmpty()
    val inboxItems = reminders.filter { it.isInbox }.sortedWith(compareBy({ it.inboxRank }, { it.id }))
    val inboxAllowed by repository.inboxAllowed.collectAsState(initial = false)
    val day = rememberReminderTime(permissionRevision).toLocalDate()
    val occurrenceFlow = remember(occurrenceController, day) { occurrenceController.observeCurrent(day) }
    val occurrenceRows by occurrenceFlow.collectAsState(initial = null)
    val occurrencesBySeries = remember(occurrenceRows) { occurrenceRows.orEmpty().groupBy { it.seriesId } }
    val context = LocalContext.current
    val snoozeStore = remember(context) { SnoozeIntervalStore.get(context) }
    val scope = rememberCoroutineScope()
    val series = rememberReminderSeriesActions(repository, scheduler)
    val snackbar = series.snackbar
    var query by rememberSaveable { mutableStateOf("") }
    var searching by rememberSaveable { mutableStateOf(false) }
    val prefs = remember(context) { context.getSharedPreferences("reminder_list_ui", Context.MODE_PRIVATE) }
    var tabName by key("reminder-list-tab-v2") {
        rememberSaveable { mutableStateOf(ReminderTab.restore(prefs.getString("tab", null)).name) }
    }
    val tab = ReminderTab.restore(tabName)
    LaunchedEffect(tabName) {
        if (tabName != tab.name || prefs.getString("tab", null) == "FAVORITES") {
            tabName = tab.name
            prefs.edit().putString("tab", tab.name).apply()
        }
    }
    var weekMode by rememberSaveable { mutableStateOf(prefs.getString("view", "list") == "week") }
    var inboxMode by rememberSaveable { mutableStateOf(prefs.getString("view", "list") == "inbox") }
    val weekState = rememberSaveableStateHolder()
    var expanded by rememberSaveable { mutableStateOf(prefs.getBoolean("expanded", true)) }
    var diagnosticsOpen by remember { mutableStateOf(false) }
    var menuId by remember { mutableStateOf<String?>(null) }
    var menuPosition by remember { mutableStateOf(IntOffset.Zero) }
    val inboxDrag = remember { InboxDragState() }
    val listState = rememberLazyListState(
        prefs.getInt("index-$tab", 0), prefs.getInt("offset-$tab", 0)
    )
    fun savePosition() {
        if (weekMode || inboxMode || query.isNotBlank() || listState.layoutInfo.totalItemsCount == 0) return
        prefs.edit().putInt("index-$tab", listState.firstVisibleItemIndex)
            .putInt("offset-$tab", listState.firstVisibleItemScrollOffset).apply()
    }
    fun restorePosition() {
        if (query.isBlank()) listState.requestScrollToItem(
            prefs.getInt("index-$tab", 0), prefs.getInt("offset-$tab", 0)
        ) else listState.requestScrollToItem(0)
    }
    DisposableEffect(prefs) { onDispose { savePosition() } }
    LaunchedEffect(listState) {
        snapshotFlow { listState.isScrollInProgress }.collect { scrolling ->
            if (!scrolling) savePosition()
        }
    }
    fun closeSearch() {
        searching = false
        val filtered = query.isNotBlank()
        query = ""
        if (filtered) restorePosition()
    }
    BackHandler(enabled = searching && !series.editorOpen) { closeSearch() }

    LaunchedEffect(openReminderId, rows) {
        val id = openReminderId ?: return@LaunchedEffect
        if (rows == null) return@LaunchedEffect
        if (reminders.any { it.id == id && it.isScheduled }) {
            series.edit(id)
        }
        onOpenReminderHandled()
    }


    suspend fun rescheduleWithWarning() {
        try {
            scheduler.reconcile("ui-permission")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            snackbar.showSnackbar("Запись сохранена, но не удалось обновить расписание")
        }
    }

    if (reminderAction != null) key(reminderAction) {
        ReminderOccurrenceDialogs(
            controller = occurrenceController,
            listTarget = null,
            notificationRequest = reminderAction,
            intervals = snoozeStore.intervals(),
            onFinished = onReminderActionHandled
        )
    }

    val now = rememberReminderTime(permissionRevision, rows, occurrenceRows)
    val lines = remember(rows, occurrencesBySeries, now) {
        reminderLines(reminders, occurrencesBySeries, now)
    }
    if (series.editorOpen) {
        if (occurrenceRows == null) return
        series.Editor(rows, occurrencesBySeries)
        return
    }
    val counts = remember(lines, inboxItems) { ReminderTab.visible.associateWith { t -> lines.count { it.matches(t) } + if (t == ReminderTab.ALL) inboxItems.size else 0 } }
    val filteredInbox = if (tab == ReminderTab.ALL) inboxItems.filter { it.title.contains(query.trim(), ignoreCase = true) } else emptyList()
    val entries = remember(lines, tab, query) { lines.filter { it.matches(tab, query.trim()) } }
    val grouped = tab == ReminderTab.ALL && entries.any { it.disabled }
    val visibleGroup = expanded || query.isNotBlank()
    val firstDisabled = if (grouped) entries.indexOfFirst { it.disabled } else entries.size
    val visible = if (grouped && !visibleGroup) entries.take(firstDisabled) else entries
    fun edit(line: ReminderLine) {
        savePosition()
        series.edit(line.item.id)
    }
    fun toggle(line: ReminderLine) {
        if (line.closed || line.item.requiresFreshDeadline(
                occurrencesBySeries[line.item.id].orEmpty(), java.time.LocalDateTime.now())) {
            savePosition()
            series.edit(line.item.id, restart = true)
            return
        }
        scope.launch {
            try {
                series.setActive(line.item.id, line.disabled)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (blocked: ReminderChangeBlocked) {
                snackbar.showSnackbar(blocked.reason)
            } catch (_: Exception) {
                snackbar.showSnackbar("Не удалось изменить напоминание")
            }
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            Row(
                Modifier.fillMaxWidth().windowInsetsPadding(
                    WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)
                )
            ) {
                ReminderListHeader(
                    searching, query, tab, counts,
                    onSearch = { searching = true },
                    onQuery = {
                        savePosition()
                        query = it
                        restorePosition()
                    },
                    onSelect = {
                        if (it != tab) {
                            savePosition()
                            tabName = it.name
                            prefs.edit().putString("tab", it.name).apply()
                            if (query.isBlank()) listState.requestScrollToItem(
                                prefs.getInt("index-${it.name}", 0), prefs.getInt("offset-${it.name}", 0)
                            ) else listState.requestScrollToItem(0)
                        }
                    },
                    onBack = { if (searching) closeSearch() else onBack() },
                    onDiagnostics = { diagnosticsOpen = true },
                    onAdd = { series.edit() },
                    weekMode = weekMode,
                    inboxMode = inboxMode, inboxCount = inboxItems.size,
                    onInbox = { savePosition(); closeSearch(); inboxMode = true; weekMode = false; menuId = null; prefs.edit().putString("view", "inbox").apply() },
                    onMode = { selected ->
                        if (selected != weekMode || inboxMode) {
                            savePosition()
                            closeSearch()
                            inboxMode = false
                            weekMode = selected
                            menuId = null
                            prefs.edit().putString("view", if (selected) "week" else "list").apply()
                        }
                    }
                )
            }
        }
    ) { insets ->
        if (rows != null && inboxMode) {
            weekState.SaveableStateProvider("inbox") { InboxPage(inboxItems, repository, series, inboxAllowed, Modifier.padding(insets)) }
        } else if (rows != null && occurrenceRows != null && weekMode) {
            weekState.SaveableStateProvider("week") {
                Column(Modifier.fillMaxSize().padding(insets).verticalScroll(rememberScrollState())
                    .padding(horizontal = 12.dp, vertical = 4.dp).testTag("reminder-week")) {
                    PermissionCard(scheduler, permissionRevision) { scope.launch { rescheduleWithWarning() } }
                    ReminderAgenda(reminders, occurrenceRows.orEmpty(), now, true, occurrenceController, series)
                }
            }
        } else if (rows != null && occurrenceRows != null) LazyColumn(
            modifier = Modifier.fillMaxSize().padding(insets).testTag("reminder-list").inboxReorderGesture(listState, inboxItems, inboxAllowed && tab == ReminderTab.ALL && query.isBlank(), inboxDrag, repository, series),
            state = listState,
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
        ) {
            item {
                PermissionCard(scheduler, permissionRevision) {
                    scope.launch { rescheduleWithWarning() }
                }
            }

            if (filteredInbox.isNotEmpty()) {
                item { Text("Inbox ${filteredInbox.size}", Modifier.padding(horizontal = 14.dp, vertical = 10.dp), style = MaterialTheme.typography.labelLarge) }
                inboxRows(filteredInbox, inboxItems, inboxAllowed, repository, series, inboxDrag)
            }
            if (entries.isEmpty() && filteredInbox.isEmpty()) {
                item { ReminderListEmpty(tab, query.isNotBlank()) }
            }
            fun LazyListScope.rowsFor(group: List<ReminderLine>) {
                items(group, key = { it.item.id }) { line ->
                    val item = line.item
                    var coordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
                    Surface(
                        Modifier.fillMaxWidth().testTag("reminder-card-${item.id}")
                            .onGloballyPositioned { coordinates = it }
                            // A horizontal drag has no action. Cancel the pending tap once it
                            // leaves touch slop, without consuming a vertical list scroll.
                            .pointerInput(Unit) {
                                awaitEachGesture {
                                    val down = awaitFirstDown(requireUnconsumed = false)
                                    awaitHorizontalTouchSlopOrCancellation(down.id) { change, _ -> change.consume() }
                                }
                            }
                    ) {
                        ReminderRow(
                            line = line,
                            today = now.toLocalDate(),
                            onEdit = { edit(line) },
                            onMenu = {
                                val bounds = coordinates?.takeIf { it.isAttached }?.boundsInRoot()
                                if (bounds != null) {
                                    menuPosition = IntOffset(bounds.right.toInt(), bounds.bottom.toInt())
                                    menuId = item.id
                                }
                            },
                            onDelete = { series.requestDelete(item) }
                        )
                    }
                }
            }
            rowsFor(visible.take(firstDisabled))
            if (grouped) {
                item {
                    Row(
                        Modifier.fillMaxWidth().testTag("reminder-disabled-group")
                            .clickable(enabled = query.isBlank()) {
                                expanded = !expanded
                                prefs.edit().putBoolean("expanded", expanded).apply()
                            }.heightIn(min = 48.dp).padding(horizontal = 14.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        val color = MaterialTheme.colorScheme.onSurfaceVariant
                        if (query.isBlank()) OutlineIcon(
                            if (visibleGroup) HubIcon.DOWN else HubIcon.CHEVRON,
                            if (visibleGroup) "Свернуть" else "Развернуть", color, 18.dp
                        )
                        Text("Выключенные " + (entries.size - firstDisabled),
                            color = color, style = MaterialTheme.typography.labelLarge)
                    }
                }
                rowsFor(visible.drop(firstDisabled))
            }
        }
    }

    // Anchor the popup outside lazy items. A sync may reorder the backing row.
    val target = lines.firstOrNull { it.item.id == menuId }
    if (target != null) {
        Box(Modifier.offset { menuPosition }) {
            ReminderListMenu(
                disabled = target.disabled, onDismiss = { menuId = null },
                onEdit = { edit(target) }, onToggle = { toggle(target) },
                onDelete = { series.requestDelete(target.item) },
                onInbox = if (inboxAllowed && target.item.canReturnToInbox(target.closed) &&
                    (target.item.repeat == "once" || occurrenceRows != null))
                    ({ series.confirmReturnToInbox(target.item, occurrencesBySeries[target.item.id].orEmpty()) }) else null,
                inboxLabel = if (target.item.repeat == "once") "В Inbox" else "Всю серию в Inbox"
            )
        }
    } else if (menuId != null) {
        LaunchedEffect(menuId) { menuId = null }
    }

    if (diagnosticsOpen) {
        ReminderDiagnosticsDialog(scheduler, onDismiss = { diagnosticsOpen = false })
    }
    series.DeleteDialog()
    series.ReturnToInboxDialog()
}

@Composable
private fun PermissionCard(
    scheduler: ReminderScheduler,
    permissionRevision: Int,
    onAllowed: () -> Unit
) {
    val context = LocalContext.current
    var permissionAttempt by remember { mutableIntStateOf(0) }
    val notificationLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { permissionAttempt++; onAllowed() }

    // Permission revision changes when returning from Android Settings.
    val notificationsAllowed = remember(permissionRevision, permissionAttempt) { scheduler.canNotify() }
    val exactAllowed = remember(permissionRevision) { scheduler.canScheduleExactly() }
    if (notificationsAllowed && exactAllowed) return

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!notificationsAllowed) {
                Text("Уведомления отключены", style = MaterialTheme.typography.titleMedium)
                Text("Для срабатывания напоминаний разрешите уведомления PocketHub.")
                OutlinedButton(onClick = {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                        context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
                        android.content.pm.PackageManager.PERMISSION_GRANTED
                        && (permissionAttempt == 0 ||
                            (context as? Activity)?.shouldShowRequestPermissionRationale(
                                Manifest.permission.POST_NOTIFICATIONS
                            ) != false)
                    ) {
                        notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    } else {
                        context.startActivity(
                            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                Uri.fromParts("package", context.packageName, null))
                        )
                    }
                }) { Text("Разрешить уведомления") }
            }
            if (!exactAllowed) {
                Text("Точное время недоступно", style = MaterialTheme.typography.titleMedium)
                Text("Пока точные будильники запрещены, уведомления могут приходить с задержкой.")
                OutlinedButton(onClick = {
                    val exactIntent = Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                        Uri.fromParts("package", context.packageName, null))
                    try {
                        context.startActivity(exactIntent)
                    } catch (_: ActivityNotFoundException) {
                        context.startActivity(
                            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                Uri.fromParts("package", context.packageName, null))
                        )
                    }
                }) { Text("Разрешить точное расписание") }
            }
        }
    }
}

@Composable
private fun ReminderRow(
    line: ReminderLine,
    today: LocalDate,
    onEdit: () -> Unit,
    onMenu: () -> Unit,
    onDelete: () -> Unit
) {
    val item = line.item
    val colors = MaterialTheme.colorScheme
    val muted = if (line.disabled) colors.onSurfaceVariant.copy(alpha = .82f) else colors.onSurfaceVariant
    Column {
        Row(
            modifier = Modifier.fillMaxWidth().heightIn(min = 60.dp)
                .combinedClickable(onClickLabel = "Редактировать", onClick = onEdit,
                    onLongClickLabel = "Меню напоминания", onLongClick = onMenu)
                .semantics {
                    customActions = listOf(
                        CustomAccessibilityAction("Изменить") { onEdit(); true },
                        CustomAccessibilityAction("Удалить") { onDelete(); true }
                    )
                },
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f).padding(start = 12.dp, top = 9.dp, bottom = 9.dp)) {
                Text(item.title, maxLines = 2, overflow = TextOverflow.Ellipsis,
                    style = if (line.disabled) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.titleSmall,
                    color = if (line.disabled) muted else colors.onSurface)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    when (line.state) {
                        OccurrenceState.MOVED -> OutlineIcon(HubIcon.CALENDAR_CLOCK, "Перенесено", muted, 15.dp)
                        OccurrenceState.SNOOZED -> OutlineIcon(HubIcon.ALARM, "Отложено", muted, 15.dp)
                        else -> Unit
                    }
                    Text(buildAnnotatedString {
                        withStyle(SpanStyle(color = if (line.overdue) colors.error else muted)) {
                            append(line.dateLabel(today))
                        }
                        line.repeatLabel?.let { append(" · $it") }
                    }, style = MaterialTheme.typography.bodySmall, color = muted)
                }
            }
            IconButton(onClick = onMenu, modifier = Modifier.testTag("reminder-menu-${item.id}")) {
                OutlineIcon(HubIcon.MORE_VERTICAL, "Меню: ${item.title}", color = colors.onSurfaceVariant, size = 19.dp)
            }
        }
        HorizontalDivider(Modifier.padding(start = 12.dp, end = 8.dp), color = colors.outlineVariant.copy(alpha = .6f))
    }
}
