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
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import dev.mishakov.pockethub.data.OccurrencePlan
import dev.mishakov.pockethub.data.ReminderChangeBlocked
import dev.mishakov.pockethub.data.ReminderEntity
import dev.mishakov.pockethub.data.ReminderRepository
import dev.mishakov.pockethub.data.hasSameSchedule
import dev.mishakov.pockethub.data.ReminderOccurrenceEntity
import dev.mishakov.pockethub.data.hasClosedSlot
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

private val editorBaseSaver = androidx.compose.runtime.saveable.listSaver<ReminderEntity, Any?>(
    save = { row ->
        listOf(row.id, row.title, row.dueLocal, row.repeat,
            row.active, row.repeatDay, row.repeatMonth, row.hourInterval, row.lastHandledLocal,
            row.explicitlyActive, row.repeatWeekdays, row.quietStartHour, row.quietEndHour, row.favorite, row.syncLocalOnly, row.kind, row.inboxRank, row.scheduleEpoch)
    },
    restore = { values ->
        ReminderEntity(values[0] as String, values[1] as String, values[2] as String?, values[3] as String,
            values[4] as Boolean, values[5] as Int?, values[6] as Int?, values[7] as Int?,
            values[8] as String?, values[9] as Boolean, values[10] as Int?, values[11] as Int?, values[12] as Int?,
            values.getOrNull(13) as? Boolean ?: false, values.getOrNull(14) as? Boolean ?: false,
            values.getOrNull(15) as? String ?: "scheduled", values.getOrNull(16) as? Long, values.getOrNull(17) as? String)
    }
)

@Composable
internal fun rememberReminderSeriesActions(
    repository: ReminderRepository,
    scheduler: ReminderScheduler
): ReminderSeriesActions {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val editorOpenState = rememberSaveable { mutableStateOf(false) }
    val editingIdState = rememberSaveable { mutableStateOf<String?>(null) }
    val restartState = rememberSaveable { mutableStateOf(false) }
    val creationDayState = rememberSaveable { mutableStateOf<String?>(null) }
    return remember(context, repository, scheduler, scope) {
        ReminderSeriesActions(context, repository, scheduler, scope, editorOpenState, editingIdState, restartState, creationDayState)
    }
}

/** Home and the reminders list edit a series through the same save, cancel and delete paths. */
internal class ReminderSeriesActions(
    private val context: Context,
    private val repository: ReminderRepository,
    private val scheduler: ReminderScheduler,
    private val scope: CoroutineScope,
    editorOpenState: MutableState<Boolean>,
    editingIdState: MutableState<String?>,
    restartState: MutableState<Boolean>,
    creationDayState: MutableState<String?>
) {
    val snackbar = SnackbarHostState()
    val inboxAllowed = repository.inboxAllowed
    var editorOpen by editorOpenState
        private set
    private var editingId by editingIdState
    private var restartRequested by restartState
    private var creationDayText by creationDayState
    private var deleting by mutableStateOf<ReminderEntity?>(null)

    fun edit(id: String? = null, restart: Boolean = false, creationDay: java.time.LocalDate? = null) {
        creationDayText = creationDay?.toString()
        restartRequested = restart
        editingId = id
        editorOpen = true
    }

    private var deletePlan: OccurrencePlan? = null
    private data class InboxTransfer(val item: ReminderEntity, val occurrences: List<ReminderOccurrenceEntity>?)
    private var returning by mutableStateOf<InboxTransfer?>(null)
    fun confirmReturnToInbox(item: ReminderEntity, occurrences: List<ReminderOccurrenceEntity>? = null) {
        returning = InboxTransfer(item, occurrences?.toList())
    }
    fun inboxChange(id: String? = null, change: suspend () -> Unit) {
        scope.launch {
            try { warnIfNotScheduled(changeAndReschedule(id, change)) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (blocked: ReminderChangeBlocked) { snackbar.showSnackbar(blocked.reason) }
            catch (_: Exception) { snackbar.showSnackbar("Не удалось сохранить дело.") }
        }
    }
    @Composable fun ReturnToInboxDialog() {
        val transfer = returning ?: return
        val item = transfer.item
        ConfirmReturnToInbox(repeating = item.repeat != "once", onDismiss = { returning = null },
            onConfirm = { returning = null; inboxChange(item.id) { repository.returnToInbox(item, transfer.occurrences) } })
    }

    fun changeFromHome(action: suspend () -> Unit) { scope.launch { action() } }

    suspend fun disable(item: ReminderEntity, plan: OccurrencePlan?) {
        warnIfNotScheduled(changeAndReschedule(item.id) {
            repository.setActive(item.id, false, expected = item, plan = plan)
        })
    }

    fun requestDelete(item: ReminderEntity, plan: OccurrencePlan? = null) {
        deletePlan = plan
        deleting = item
    }

    suspend fun setActive(id: String, active: Boolean) {
        warnIfNotScheduled(changeAndReschedule(id.takeUnless { active }) { repository.setActive(id, active, checkDeadline = true) })
    }

    private suspend fun changeAndReschedule(
        cancelSeries: String? = null, change: suspend () -> Unit
    ): Boolean =
        withContext(Dispatchers.IO + NonCancellable) {
            // Database transactions and scheduler work must not inherit Compose's
            // frame dispatcher. Finish a committed edit even if the editor closes.
            // Never wait for a snackbar in this context.
            ReminderDiagnostics.record(context, "UI_MUTATION_START")
            change()
            ReminderDiagnostics.record(context, "UI_MUTATION_COMMITTED")
            // A notification-service failure after a successful transaction
            // must still let the scheduler re-evaluate the next alarm.
            val dismissed = try {
                cancelSeries?.let { ReminderNotifications.cancelSeries(context, it) }
                true
            } catch (error: RuntimeException) {
                Log.e("PocketHubReminder", "Unable to dismiss reminder", error)
                false
            }
            try {
                scheduler.reconcile("ui-change")
                dismissed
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
    fun Editor(rows: List<ReminderEntity>?, bySeries: Map<String, List<ReminderOccurrenceEntity>>) {
        val id = editingId
        val initial = rows?.firstOrNull { it.id == id }
        if (id != null && rows == null) {
            Text("Загрузка напоминания…", Modifier.padding(HubSpacing.page))
            return
        }
        // Hold the base even after a remote deletion. Restoring the draft after
        // rotation must also restore its original version, never the latest row.
        val expected = if (id == null) null else {
            // Restore the saved row even when it disappeared while the activity was recreated.
            val snapshot = rememberSaveable(id, saver = editorBaseSaver) {
                initial ?: ReminderEntity("", "", "", "", false, null, null)
            }
            snapshot.takeIf { it.id == id }
        }
        val exceptions = id?.let { bySeries[it] }.orEmpty()
        val closed = rememberSaveable(id) { expected?.hasClosedSlot(exceptions) == true }
        if (id == null || expected != null) {
            val inboxAllowed by repository.inboxAllowed.collectAsState(initial = false)
            ReminderEditorScreen(
                initial = expected, inboxAllowed = inboxAllowed,
                exceptions = exceptions,
                completed = closed,
                restart = restartRequested,
                creationDay = creationDayText?.let(java.time.LocalDate::parse),
                onClose = { editorOpen = false },
                onSave = { item, activityChanged, confirmedOccurrences ->
                    val scheduleChanged = expected == null || !expected.hasSameSchedule(item)
                    val restart = closed && (restartRequested || activityChanged || scheduleChanged)
                    val scheduled = changeAndReschedule(id?.takeIf { scheduleChanged || restart || !item.active }) {
                        if (id == null) repository.save(item, activeChanged = activityChanged)
                        else repository.saveEdit(item, activityChanged, expected, restart, confirmedOccurrences)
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
        AlertDialog(
            onDismissRequest = { if (!deleteInProgress) deleting = null },
            title = { Text(if (item.kind == "inbox") "Удалить дело?" else if (item.repeat == "once") "Удалить напоминание?" else "Удалить всю серию?") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("«${item.title}»")
                    Text(if (item.kind == "inbox") "Дело будет удалено." else if (item.syncLocalOnly) "Напоминание будет удалено с этого устройства."
                        else if (item.repeat != "once") "Все её срабатывания на всех устройствах будут удалены."
                        else "Напоминание будет удалено со всех синхронизируемых устройств.")
                    deleteError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                }
            },
            confirmButton = {
                TextButton(enabled = !deleteInProgress, onClick = {
                    if (deleteInProgress) return@TextButton
                    deleteInProgress = true
                    deleteError = null
                    scope.launch {
                        try {
                            val scheduled = changeAndReschedule(item.id) {
                                repository.deleteConfirmed(item, deletePlan)
                            }
                            deleting = null
                            warnIfNotScheduled(scheduled)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (blocked: ReminderChangeBlocked) {
                            deleteError = blocked.reason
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
internal fun ConfirmReturnToInbox(repeating: Boolean = false, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    AlertDialog(onDismissRequest = onDismiss,
        title = { Text(if (repeating) "Перенести всю серию в Inbox?" else "Перенести в Inbox?") },
        text = { Text(if (repeating) "Повторения и назначенные сроки будут отменены" else "Срок и уведомление будут сняты.") },
        confirmButton = { TextButton(onClick = onConfirm) { Text("В Inbox") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Отмена") } })
}
