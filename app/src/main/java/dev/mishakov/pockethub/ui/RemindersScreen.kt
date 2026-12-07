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
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import dev.mishakov.pockethub.data.ReminderEntity
import dev.mishakov.pockethub.data.ReminderRepository
import dev.mishakov.pockethub.model.ReminderDates
import dev.mishakov.pockethub.model.ReminderRecurrence
import dev.mishakov.pockethub.model.RepeatRule
import dev.mishakov.pockethub.notifications.ReminderScheduler
import java.time.ZonedDateTime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun RemindersScreen(repository: ReminderRepository, scheduler: ReminderScheduler, permissionRevision: Int) {
    val reminders by repository.reminders.collectAsState(initial = emptyList())
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    var editorOpen by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<ReminderEntity?>(null) }
    var deleting by remember { mutableStateOf<ReminderEntity?>(null) }
    var deleteInProgress by remember { mutableStateOf(false) }
    var deleteError by remember { mutableStateOf<String?>(null) }
    var diagnosticsOpen by remember { mutableStateOf(false) }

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
        snackbarHost = { SnackbarHost(snackbar) },
        floatingActionButton = {
            FloatingActionButton(onClick = { editing = null; editorOpen = true }) {
                Text("+", style = MaterialTheme.typography.headlineMedium)
            }
        }
    ) { insets ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(insets),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 24.dp, bottom = 96.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("PocketHub", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                    Text("Напоминания", style = MaterialTheme.typography.headlineMedium)
                    TextButton(onClick = { diagnosticsOpen = true }) {
                        Text("Диагностика уведомлений")
                    }
                    PermissionCard(scheduler, permissionRevision) {
                        scope.launch { rescheduleWithWarning() }
                    }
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
                    ReminderRow(
                        item = item,
                        onEdit = { editing = item; editorOpen = true },
                        onDelete = { deleteError = null; deleting = item },
                        onToggle = { active ->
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
                        }
                    )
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
    onEdit: () -> Unit,
    onDelete: () -> Unit,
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

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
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
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = onEdit) { Text("Изменить") }
                TextButton(onClick = onDelete) { Text("Удалить") }
            }
        }
    }
}
