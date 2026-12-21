package dev.mishakov.pockethub.ui

import android.content.Context
import android.util.Log
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import dev.mishakov.pockethub.data.ReminderChangeBlocked
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import dev.mishakov.pockethub.data.ReminderEntity
import dev.mishakov.pockethub.data.ReminderRepository
import dev.mishakov.pockethub.data.hasSameSchedule
import dev.mishakov.pockethub.notifications.ReminderDiagnostics
import dev.mishakov.pockethub.notifications.ReminderNotifications
import dev.mishakov.pockethub.notifications.ReminderScheduler
import dev.mishakov.pockethub.ui.theme.HubHeader
import dev.mishakov.pockethub.ui.theme.HubSpacing
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun rememberReminderSeriesActions(
    repository: ReminderRepository,
    scheduler: ReminderScheduler
): ReminderSeriesActions {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val editorOpenState = rememberSaveable { mutableStateOf(false) }
    val editingIdState = rememberSaveable { mutableStateOf<String?>(null) }
    return remember(context, repository, scheduler, scope) {
        ReminderSeriesActions(context, repository, scheduler, scope, editorOpenState, editingIdState)
    }
}

/** Home and the reminders list edit a series through the same save, cancel and delete paths. */
internal class ReminderSeriesActions(
    private val context: Context,
    private val repository: ReminderRepository,
    private val scheduler: ReminderScheduler,
    private val scope: CoroutineScope,
    editorOpenState: MutableState<Boolean>,
    editingIdState: MutableState<String?>
) {
    val snackbar = SnackbarHostState()
    var editorOpen by editorOpenState
        private set
    private var editingId by editingIdState
    private var deleting by mutableStateOf<ReminderEntity?>(null)

    fun edit(id: String? = null) {
        editingId = id
        editorOpen = true
    }

    fun requestDelete(item: ReminderEntity) {
        deleting = item
    }

    suspend fun setActive(id: String, active: Boolean) {
        warnIfNotScheduled(changeAndReschedule { repository.setActive(id, active) })
    }

    private suspend fun changeAndReschedule(change: suspend () -> Unit): Boolean =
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

    private fun warnIfNotScheduled(success: Boolean) {
        if (!success) scope.launch {
            snackbar.showSnackbar("Запись сохранена, но не удалось обновить расписание")
        }
    }

    @Composable
    fun Editor(rows: List<ReminderEntity>?, completedIds: Set<String> = emptySet()) {
        val id = editingId
        val initial = rows?.firstOrNull { it.id == id }
        if (id == null || initial != null) {
            ReminderEditorScreen(
                initial = initial,
                completed = id in completedIds,
                onClose = { editorOpen = false },
                onSave = { item, activityChanged ->
                    val scheduleChanged = initial == null || !initial.hasSameSchedule(item)
                    val scheduled = changeAndReschedule {
                        if (id == null) repository.save(item, activeChanged = activityChanged)
                        else repository.saveEdit(item, activityChanged)
                        if (scheduleChanged) ReminderNotifications.cancelSeries(context, item.id)
                    }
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
    }

    @Composable
    fun DeleteDialog() {
        val item = deleting ?: return
        var deleteInProgress by remember(item.id) { mutableStateOf(false) }
        var deleteError by remember(item.id) { mutableStateOf<String?>(null) }
        var checking by remember(item.id) { mutableStateOf(true) }
        var reason by remember(item.id) { mutableStateOf<String?>(null) }
        LaunchedEffect(item.id) {
            reason = try {
                withContext(Dispatchers.IO) { repository.deletionBlockReason(item.id) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                "Невозможно проверить историю. Попробуйте ещё раз."
            }
            checking = false
        }
        AlertDialog(
            onDismissRequest = { if (!deleteInProgress) deleting = null },
            title = { Text("Удалить напоминание?") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("«${item.title}»")
                    when {
                        checking -> Text("Проверяем историю…")
                        reason != null -> Text(reason.orEmpty(), color = MaterialTheme.colorScheme.error)
                        else -> {
                            Text(if (item.syncLocalOnly) "Напоминание будет удалено с этого устройства."
                                else "Напоминание будет удалено со всех синхронизируемых устройств.")
                            Text("Истории срабатываний на этом устройстве нет.", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    deleteError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                }
            },
            confirmButton = {
                TextButton(enabled = !deleteInProgress && !checking && reason == null, onClick = {
                    if (deleteInProgress) return@TextButton
                    deleteInProgress = true
                    deleteError = null
                    scope.launch {
                        try {
                            val scheduled = changeAndReschedule { repository.deleteConfirmed(item.id) }
                            ReminderNotifications.cancelSeries(context, item.id)
                            deleting = null
                            warnIfNotScheduled(scheduled)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (blocked: ReminderChangeBlocked) {
                            reason = blocked.reason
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
