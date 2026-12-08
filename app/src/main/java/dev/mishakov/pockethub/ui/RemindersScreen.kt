package dev.mishakov.pockethub.ui

import android.Manifest
import android.app.Activity
import android.app.AlarmManager
import android.content.ActivityNotFoundException
import android.content.Intent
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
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
import androidx.compose.ui.unit.dp
import dev.mishakov.pockethub.data.ReminderEntity
import dev.mishakov.pockethub.data.ReminderRepository
import dev.mishakov.pockethub.model.ReminderDates
import dev.mishakov.pockethub.model.ReminderRecurrence
import dev.mishakov.pockethub.model.RepeatRule
import dev.mishakov.pockethub.notifications.ReminderScheduler
import dev.mishakov.pockethub.ui.theme.HubHeader
import dev.mishakov.pockethub.ui.theme.HubIcon
import dev.mishakov.pockethub.ui.theme.HubSpacing
import dev.mishakov.pockethub.ui.theme.OutlineIcon
import java.time.ZonedDateTime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun RemindersScreen(
    repository: ReminderRepository,
    scheduler: ReminderScheduler,
    permissionRevision: Int,
    onBack: () -> Unit
) {
    val reminders by repository.reminders.collectAsState(initial = emptyList())
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    var editorOpen by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<ReminderEntity?>(null) }
    var deleting by remember { mutableStateOf<ReminderEntity?>(null) }
    var deleteInProgress by remember { mutableStateOf(false) }
    var deleteError by remember { mutableStateOf<String?>(null) }
    var diagnosticsOpen by remember { mutableStateOf(false) }
    var revealedId by remember { mutableStateOf<String?>(null) }
    val reminderCoordinates = remember { mutableMapOf<String, LayoutCoordinates>() }
    var screenCoordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
    BackHandler(enabled = revealedId != null) { revealedId = null }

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
        withContext(NonCancellable) {
            // Finishing a committed edit must not depend on the dialog/activity
            // still being alive. Never wait for a snackbar in this context.
            change()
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
                        OutlineIcon(HubIcon.INFO, "Диагностика уведомлений")
                    }
                }
            }
        },
        floatingActionButton = {
            FloatingActionButton(onClick = { revealedId = null; editing = null; editorOpen = true }) {
                OutlineIcon(HubIcon.ADD, "Добавить напоминание")
            }
        }
    ) { insets ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(insets).testTag("reminder-list"),
            contentPadding = PaddingValues(start = HubSpacing.page, end = HubSpacing.page, top = HubSpacing.gap, bottom = 96.dp),
            verticalArrangement = Arrangement.spacedBy(HubSpacing.gap)
        ) {
            item {
                PermissionCard(scheduler, permissionRevision) {
                    scope.launch { rescheduleWithWarning() }
                }
            }

            if (reminders.isEmpty()) {
                item {
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Text("Список пуст", style = MaterialTheme.typography.titleLarge)
                            Text("Нажмите +, чтобы создать первое напоминание.")
                        }
                    }
                }
            } else {
                items(reminders, key = { it.id }) { item ->
                    DisposableEffect(item.id) {
                        onDispose { reminderCoordinates.remove(item.id) }
                    }
                    ReminderSwipeCard(
                        revealed = revealedId == item.id,
                        onRevealChange = { open ->
                            if (open) revealedId = item.id
                            else if (revealedId == item.id) revealedId = null
                        },
                        modifier = Modifier.onGloballyPositioned { coordinates ->
                            reminderCoordinates[item.id] = coordinates
                        },
                        onEdit = { revealedId = null; editing = item; editorOpen = true },
                        onDelete = { revealedId = null; deleteError = null; deleting = item }
                    ) {
                        ReminderRow(item, onToggle = { active ->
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
                        })
                    }
                }
            }
        }
    }

    if (diagnosticsOpen) {
        ReminderDiagnosticsDialog(scheduler, onDismiss = { diagnosticsOpen = false })
    }

    if (editorOpen) {
        ReminderEditorDialog(
            initial = editing,
            onDismiss = { editorOpen = false },
            onSave = { item ->
                val scheduled = changeAndReschedule { repository.save(item) }
                editorOpen = false
                warnIfNotScheduled(scheduled)
            }
        )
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
    item: ReminderEntity,
    onToggle: (Boolean) -> Unit
) {
    val rule = RepeatRule.fromKey(item.repeat)
    val original = ReminderDates.parseStorage(item.dueLocal)
    val now = ZonedDateTime.now()
    val surrounding = original?.let { ReminderRecurrence.around(it, rule, item.hourInterval, now) }
    val overdue = item.active && surrounding?.latestDue != null &&
        ReminderRecurrence.isUnseen(item.lastHandledLocal, surrounding.latestDue)
    val next = surrounding?.nextDue?.let { upcoming ->
        val handled = item.lastHandledLocal?.let(ReminderDates::parseStorage)
        if (handled != null && !upcoming.isAfter(handled)) {
            ReminderRecurrence.around(original, rule, item.hourInterval, handled).nextDue
        } else upcoming
    }

    val repeatLabel = if (rule == RepeatRule.HOURLY && item.hourInterval != null) {
        "Каждые " + item.hourInterval + " ч"
    } else rule.title

    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = HubSpacing.card, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(HubSpacing.gap)
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(item.title, style = MaterialTheme.typography.titleMedium)
            Text(
                when {
                    !item.active -> "Назначено: " + ReminderDates.formatDisplay(item.dueLocal)
                    next != null -> "Следующее: " + ReminderDates.formatDisplay(ReminderDates.formatStorage(next))
                    else -> ReminderDates.formatDisplay(item.dueLocal)
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                repeatLabel + when {
                    !item.active -> " · Выключено"
                    overdue -> " · Ожидает уведомления"
                    else -> ""
                },
                style = MaterialTheme.typography.bodySmall,
                color = if (overdue) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Switch(checked = item.active, onCheckedChange = onToggle)
    }
}
