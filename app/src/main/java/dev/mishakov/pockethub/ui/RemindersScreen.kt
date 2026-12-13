package dev.mishakov.pockethub.ui

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.BackHandler
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import dev.mishakov.pockethub.data.OccurrenceTarget
import dev.mishakov.pockethub.data.ReminderEntity
import dev.mishakov.pockethub.data.ReminderOccurrenceEntity
import dev.mishakov.pockethub.data.ReminderRepository
import dev.mishakov.pockethub.data.SnoozeIntervalStore
import dev.mishakov.pockethub.data.hasSameSchedule
import dev.mishakov.pockethub.data.reminderListEntries
import dev.mishakov.pockethub.data.ReminderListEntry
import dev.mishakov.pockethub.model.OccurrenceState
import dev.mishakov.pockethub.model.RepeatRule
import dev.mishakov.pockethub.notifications.ReminderDiagnostics
import dev.mishakov.pockethub.notifications.ReminderNotifications
import dev.mishakov.pockethub.notifications.ReminderOccurrenceController
import dev.mishakov.pockethub.notifications.ReminderScheduler
import dev.mishakov.pockethub.ui.theme.HubCard
import dev.mishakov.pockethub.ui.theme.HubHeader
import dev.mishakov.pockethub.ui.theme.HubIcon
import dev.mishakov.pockethub.ui.theme.HubIconTile
import dev.mishakov.pockethub.ui.theme.HubSpacing
import dev.mishakov.pockethub.ui.theme.HubSwitch
import dev.mishakov.pockethub.ui.theme.OutlineIcon
import java.time.ZonedDateTime
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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
    val occurrenceFlow = remember(occurrenceController) { occurrenceController.observeAll() }
    val occurrenceRows by occurrenceFlow.collectAsState(initial = emptyList())
    val occurrencesBySeries = remember(occurrenceRows) { occurrenceRows.groupBy { it.seriesId } }
    val context = LocalContext.current
    val snoozeStore = remember(context) { SnoozeIntervalStore.get(context) }
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    var editorOpen by rememberSaveable { mutableStateOf(false) }
    var editingId by rememberSaveable { mutableStateOf<String?>(null) }
    var deleting by remember { mutableStateOf<ReminderEntity?>(null) }
    var deleteInProgress by remember { mutableStateOf(false) }
    var deleteError by remember { mutableStateOf<String?>(null) }
    var diagnosticsOpen by remember { mutableStateOf(false) }
    var revealedId by remember { mutableStateOf<String?>(null) }
    var actionTarget by remember { mutableStateOf<OccurrenceTarget?>(null) }
    val reminderCoordinates = remember { mutableMapOf<String, LayoutCoordinates>() }
    var screenCoordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
    val listState = rememberLazyListState()
    BackHandler(enabled = revealedId != null) { revealedId = null }

    LaunchedEffect(openReminderId, rows) {
        val id = openReminderId ?: return@LaunchedEffect
        if (rows == null) return@LaunchedEffect
        if (reminders.any { it.id == id }) {
            revealedId = null
            editingId = id
            editorOpen = true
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

    suspend fun changeAndReschedule(change: suspend () -> Unit): Boolean =
        withContext(Dispatchers.IO + NonCancellable) {
            // Database transactions and scheduler work must not inherit Compose's
            // frame dispatcher. Finish a committed edit even if the editor closes.
            // Never wait for a snackbar in this context.
            ReminderDiagnostics.record(context, "UI_MUTATION_START")
            change()
            ReminderDiagnostics.record(context, "UI_MUTATION_COMMITTED")
            try {
                scheduler.reconcile("ui-change")
                true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.e("PocketHubReminder", "Unable to update schedule after mutation", error)
                false
            }
        }

    fun warnIfNotScheduled(success: Boolean) {
        if (!success) scope.launch {
            snackbar.showSnackbar("Запись сохранена, но не удалось обновить расписание")
        }
    }

    if (editorOpen) {
        val id = editingId
        val initial = reminders.firstOrNull { it.id == id }
        if (id == null || initial != null) {
            ReminderEditorScreen(
                initial = initial,
                onClose = { editorOpen = false },
                onSave = { item, activityChanged ->
                    val scheduleChanged = initial == null || !initial.hasSameSchedule(item)
                    if (scheduleChanged) ReminderNotifications.cancelSeries(context, item.id)
                    val scheduled = changeAndReschedule { repository.save(item, activeChanged = activityChanged) }
                    editorOpen = false
                    warnIfNotScheduled(scheduled)
                }
            )
        } else {
            BackHandler { editorOpen = false }
            Scaffold { padding ->
                Column(Modifier.fillMaxSize().padding(padding)) {
                    HubHeader("Редактирование", onBack = { editorOpen = false })
                    if (rows != null) Text("Напоминание не найдено", Modifier.padding(HubSpacing.page))
                }
            }
        }
        if (reminderAction != null) {
            ReminderOccurrenceDialogs(
                controller = occurrenceController,
                listTarget = null,
                notificationRequest = reminderAction,
                intervals = snoozeStore.intervals(),
                onFinished = onReminderActionHandled
            )
        }
        return
    }

    var clockRevision by remember { mutableIntStateOf(0) }
    DisposableEffect(context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                clockRevision++
            }
        }
        val filter = IntentFilter(Intent.ACTION_TIME_TICK).apply {
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
        }
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        onDispose { context.unregisterReceiver(receiver) }
    }
    val now = remember(clockRevision, permissionRevision, rows, occurrenceRows) { ZonedDateTime.now() }

    val entries = remember(rows, occurrencesBySeries, now) {
        reminderListEntries(reminders, occurrencesBySeries, now)
    }

    Scaffold(
        modifier = Modifier.onGloballyPositioned { screenCoordinates = it }.pointerInput(Unit) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                val coordinates = screenCoordinates
                val id = revealedId
                val bounds = reminderCoordinates[id]?.takeIf { it.isAttached }?.boundsInRoot()
                val outside = coordinates?.takeIf { it.isAttached }?.localToRoot(down.position)
                    ?.let { bounds?.contains(it) != true } ?: false
                if (id != null && outside &&
                    waitForUpOrCancellation(PointerEventPass.Initial) != null && revealedId == id
                ) {
                    revealedId = null
                }
            }
        },
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            Row(
                Modifier.fillMaxWidth().windowInsetsPadding(
                    WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)
                )
            ) {
                HubHeader("Напоминания", onBack = { if (revealedId != null) revealedId = null else onBack() }) {
                    IconButton(onClick = { revealedId = null; diagnosticsOpen = true }) {
                        OutlineIcon(HubIcon.INFO, "Диагностика уведомлений", color = MaterialTheme.colorScheme.onSurfaceVariant, size = 20.dp)
                    }
                    IconButton(onClick = { revealedId = null; editingId = null; editorOpen = true }) {
                        OutlineIcon(HubIcon.ADD, "Добавить напоминание")
                    }
                }
            }
        }
    ) { insets ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(insets).testTag("reminder-list"),
            state = listState,
            contentPadding = PaddingValues(start = HubSpacing.page, end = HubSpacing.page, top = HubSpacing.gap, bottom = HubSpacing.page),
            verticalArrangement = Arrangement.spacedBy(HubSpacing.gap)
        ) {
            item {
                PermissionCard(scheduler, permissionRevision) {
                    scope.launch { rescheduleWithWarning() }
                }
            }

            if (rows != null && reminders.isEmpty()) {
                item {
                    HubCard(modifier = Modifier.fillMaxWidth()) {
                        Text("Нажмите +, чтобы создать первое напоминание.", Modifier.padding(HubSpacing.card))
                    }
                }
            } else {
                items(entries, key = { it.item.id }) { entry ->
                    val item = entry.item
                    DisposableEffect(item.id) {
                        onDispose { reminderCoordinates.remove(item.id) }
                    }
                    ReminderSwipeCard(
                        revealed = revealedId == item.id,
                        onRevealChange = { open ->
                            if (open) revealedId = item.id
                            else if (revealedId == item.id) revealedId = null
                        },
                        modifier = Modifier.testTag("reminder-card-${item.id}").onGloballyPositioned { coordinates ->
                            reminderCoordinates[item.id] = coordinates
                        },
                        onEdit = { revealedId = null; editingId = item.id; editorOpen = true },
                        onDelete = { revealedId = null; deleteError = null; deleting = item }
                    ) {
                        ReminderRow(
                            entry = entry,
                            now = now,
                            exceptions = occurrencesBySeries[item.id].orEmpty(),
                            onFavorite = {
                                revealedId = null
                                scope.launch {
                                    try { repository.setFavorite(item.id, !item.favorite) }
                                    catch (cancelled: CancellationException) { throw cancelled }
                                    catch (_: Exception) { snackbar.showSnackbar("Не удалось изменить избранное") }
                                }
                            },
                            onToggle = { active ->
                                revealedId = null
                                scope.launch {
                                    try {
                                        warnIfNotScheduled(changeAndReschedule {
                                            repository.setActive(item.id, active)
                                        })
                                    } catch (cancelled: CancellationException) {
                                        throw cancelled
                                    } catch (_: Exception) {
                                        snackbar.showSnackbar("Не удалось изменить напоминание")
                                    }
                                }
                            },
                            onActions = {
                                revealedId = null
                                scope.launch {
                                    val target = try {
                                        withContext(Dispatchers.IO) {
                                            occurrenceController.nextTarget(item.id)
                                        }
                                    } catch (cancelled: CancellationException) {
                                        throw cancelled
                                    } catch (_: Exception) {
                                        null
                                    }
                                    if (target != null) actionTarget = target
                                    else snackbar.showSnackbar("Нет срабатывания для управления")
                                }
                            }
                        )
                    }
                }
            }
        }
    }

    if (diagnosticsOpen) {
        ReminderDiagnosticsDialog(scheduler, onDismiss = { diagnosticsOpen = false })
    }

    deleting?.let { item ->
        AlertDialog(
            onDismissRequest = { if (!deleteInProgress) deleting = null },
            title = { Text("Удалить напоминание?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("«" + item.title + "» будет удалено с этого устройства.")
                    deleteError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                }
            },
            confirmButton = {
                TextButton(enabled = !deleteInProgress, onClick = {
                    deleteInProgress = true
                    deleteError = null
                    scope.launch {
                        try {
                            val scheduled = changeAndReschedule { repository.delete(item.id) }
                            ReminderNotifications.cancelSeries(context, item.id)
                            deleting = null
                            warnIfNotScheduled(scheduled)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            deleteError = "Не удалось удалить напоминание. Попробуйте ещё раз."
                        } finally {
                            deleteInProgress = false
                        }
                    }
                }) { Text(if (deleteInProgress) "Удаление…" else "Удалить") }
            },
            dismissButton = {
                TextButton(enabled = !deleteInProgress, onClick = { deleting = null }) { Text("Отмена") }
            }
        )
    }

    ReminderOccurrenceDialogs(
        controller = occurrenceController,
        listTarget = actionTarget,
        notificationRequest = if (actionTarget == null) reminderAction else null,
        intervals = snoozeStore.intervals(),
        onFinished = {
            if (actionTarget != null) actionTarget = null
            else onReminderActionHandled()
        }
    )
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
    entry: ReminderListEntry,
    onFavorite: () -> Unit,
    now: ZonedDateTime,
    exceptions: List<ReminderOccurrenceEntity>,
    onToggle: (Boolean) -> Unit,
    onActions: () -> Unit
) {
    val item = entry.item
    val rule = RepeatRule.fromKey(item.repeat)
    val pendingException = entry.exception
    val shownTime = entry.shownTime
    val skippedToday = exceptions.count {
        it.stateValue() == OccurrenceState.SKIPPED &&
            it.originalDateTime()?.toLocalDate() == now.toLocalDate()
    }
    val overdue = item.active && shownTime != null && !shownTime.atZone(now.zone).isAfter(now)
    val delivered = rule == RepeatRule.ONCE && item.lastHandledLocal != null
    val repeatLabel = when (rule) {
        RepeatRule.HOURLY -> buildString {
            append(item.hourInterval?.let { "Каждые $it ч" } ?: rule.title)
            if (item.quietStartHour != null && item.quietEndHour != null) {
                append(" · Тихие часы ${quietHourLabel(item.quietStartHour)}–${quietHourLabel(item.quietEndHour)}")
            }
        }
        RepeatRule.CUSTOM_WEEKDAYS -> weekdayLabels.filterIndexed { index, _ ->
            ((item.repeatWeekdays ?: 0) and (1 shl index)) != 0
        }.joinToString(", ").ifEmpty { rule.title }
        else -> rule.title
    }
    val status = when {
        pendingException?.stateValue() == OccurrenceState.MOVED -> " · Перенесено"
        pendingException != null -> " · Отложено"
        skippedToday > 0 -> " · Пропущено сегодня: $skippedToday"
        overdue -> " · Ожидает уведомления"
        rule == RepeatRule.ONCE && exceptions.any { it.stateValue() == OccurrenceState.COMPLETED } -> " · Выполнено"
        delivered -> " · Доставлено на этом устройстве"
        else -> ""
    }

    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 86.dp)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        IconButton(onClick = onFavorite, modifier = Modifier.testTag("favorite-${item.id}")) {
            OutlineIcon(HubIcon.STAR,
                if (item.favorite) "Убрать из избранного: ${item.title}" else "В избранное: ${item.title}",
                color = if (item.favorite) androidx.compose.ui.graphics.Color(0xFFE9A425)
                    else MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(item.title, style = MaterialTheme.typography.titleSmall)
            Text(
                shownTime?.let { shortWhen(it.atZone(now.zone).toLocalDateTime(), now.toLocalDate()) }
                    ?: "Нет ближайшего срабатывания",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                repeatLabel + status,
                style = MaterialTheme.typography.bodySmall,
                color = if (overdue) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        if (item.active && item.explicitlyActive) {
            IconButton(
                onClick = onActions,
                modifier = Modifier.testTag("occurrence-actions-${item.id}")
            ) {
                OutlineIcon(
                    HubIcon.SLIDERS,
                    "Срабатывания: ${item.title}",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    size = 20.dp
                )
            }
        }
        HubSwitch(item.explicitlyActive, onToggle, Modifier.semantics { contentDescription = "Активно: ${item.title}" })
    }
}

private val shortDate = DateTimeFormatter.ofPattern("d MMMM", Locale.forLanguageTag("ru-RU"))
private val longDate = DateTimeFormatter.ofPattern("d MMMM yyyy", Locale.forLanguageTag("ru-RU"))
private val reminderTime = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)

private fun shortWhen(dateTime: LocalDateTime, today: LocalDate): String {
    val day = when (dateTime.toLocalDate()) {
        today -> "Сегодня"
        today.plusDays(1) -> "Завтра"
        else -> dateTime.format(if (dateTime.year == today.year) shortDate else longDate)
    }
    return "$day · ${dateTime.format(reminderTime)}"
}
