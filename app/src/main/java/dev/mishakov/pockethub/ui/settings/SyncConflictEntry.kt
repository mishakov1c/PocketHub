package dev.mishakov.pockethub.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.sync.AndroidSyncConfigSource
import dev.mishakov.pockethub.sync.ConflictDeliveryState
import dev.mishakov.pockethub.sync.ConflictProgress
import dev.mishakov.pockethub.sync.ConflictResolutionResult
import dev.mishakov.pockethub.sync.ConflictKind
import dev.mishakov.pockethub.sync.HistoricalOccurrenceVariant
import dev.mishakov.pockethub.sync.SyncRevision
import dev.mishakov.pockethub.sync.deliveryState
import dev.mishakov.pockethub.sync.ConflictOutcome
import dev.mishakov.pockethub.sync.ReminderCloudSync
import dev.mishakov.pockethub.sync.SeriesConflictCodec
import dev.mishakov.pockethub.sync.SyncConflictView
import dev.mishakov.pockethub.sync.loadSyncConflictViews
import dev.mishakov.pockethub.sync.observeSyncConflictViews
import dev.mishakov.pockethub.sync.syncErrorMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun rememberSyncCloud(
    database: ReminderDatabase,
    source: AndroidSyncConfigSource? = null
): ReminderCloudSync {
    val context = LocalContext.current
    val testFactory = SyncPanelTestHooks.storeFactory
    return remember(context, database, source, testFactory) {
        val config = source ?: AndroidSyncConfigSource(context)
        if (testFactory != null) ReminderCloudSync(
            context, database, config, scheduleDelivery = { true }, storeFactory = testFactory
        ) else ReminderCloudSync(context, database, config)
    }
}

/** Home and Settings share one picker, one captured decision and one resolution path. */
@Composable
internal fun SyncConflictEntry(
    database: ReminderDatabase,
    cloud: ReminderCloudSync,
    busyState: MutableState<Boolean> = remember { mutableStateOf(false) },
    onResult: (Boolean, String?) -> Unit = { _, _ -> },
    trigger: @Composable (count: Int, historicalCount: Int, open: () -> Unit) -> Unit
) {
    val conflicts by remember(database) { observeSyncConflictViews(database) }
        .collectAsStateWithLifecycle(initialValue = emptyList())
    val scope = rememberCoroutineScope()
    var busy by busyState
    var showConflictList by remember { mutableStateOf(false) }
    var activeConflict by remember { mutableStateOf<SyncConflictView?>(null) }
    var feedback by remember { mutableStateOf<String?>(null) }
    var progress by remember { mutableStateOf(ConflictProgress.WAITING) }
    var saved by remember { mutableStateOf<Pair<String, ConflictResolutionResult>?>(null) }

    // A background sync can remove a conflict while the picker is open. Never
    // replace a displayed decision silently or leave an empty picker on screen.
    LaunchedEffect(conflicts, busy, activeConflict) {
        if (!busy) {
            if (conflicts.isEmpty()) showConflictList = false
            activeConflict?.let { selected ->
                if (conflicts.none { it.kind == selected.kind && it.recordId == selected.recordId }) {
                    activeConflict = null
                }
            }
        }
    }

    fun resolveConflict(conflict: SyncConflictView, keepLocal: Boolean, variant: HistoricalOccurrenceVariant? = null) {
        if (busy || activeConflict != conflict) return
        busy = true
        progress = ConflictProgress.WAITING
        feedback = null
        saved = null
        onResult(false, null)
        scope.launch {
            try {
                val result = if (conflict.kind == ConflictKind.SERIES) {
                    cloud.resolveSeriesConflict(
                        conflict.recordId, keepLocal, requireNotNull(conflict.series)
                    ) { progress = it }
                } else {
                    cloud.resolveConflict(
                        conflict.recordId, keepLocal, requireNotNull(conflict.snapshot).expectation.copy(
                            historicalChoice=variant?.let { SyncRevision(it.counter,it.device) })
                    ) { progress = it }
                }
                when (result.outcome) {
                    ConflictOutcome.RESOLVED -> {
                        activeConflict = null
                        val summary = when {
                            conflict.historicalActions != null -> "Решение прежнего срабатывания сохранено. Расписание серии не изменилось."
                            keepLocal && conflict.series?.kind == SeriesConflictCodec.DELETE ->
                                "Напоминание сохранено только на этом устройстве."
                            keepLocal -> "Ваш вариант сохранён на телефоне."
                            else -> "Облачный вариант применён на телефоне."
                        }
                        saved = summary to result
                        onResult(true, null)
                    }
                    ConflictOutcome.STALE, ConflictOutcome.MISSING -> {
                        activeConflict = loadSyncConflictViews(database).firstOrNull {
                            it.kind == conflict.kind && it.recordId == conflict.recordId
                        }
                        feedback = if (activeConflict == null) "Конфликт уже устранён."
                            else "Запись изменилась. Показан актуальный конфликт."
                    }
                    ConflictOutcome.UNSUPPORTED -> {
                        feedback = if (conflict.kind == ConflictKind.SERIES)
                            "Этот вариант пока нельзя применить безопасно. Решение не сохранено; проверьте синхронизацию."
                        else "Срабатывание больше не входит в расписание. Примите облачный вариант."
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                feedback = "Не удалось разрешить конфликт: ${syncErrorMessage(error)}"
            } finally {
                feedback?.let { onResult(false, it) }
                busy = false
            }
        }
    }

    if (conflicts.isNotEmpty()) {
        trigger(conflicts.size,conflicts.count { it.historicalActions != null }) {
            if (!busy && conflicts.isNotEmpty()) {
                feedback = null
                activeConflict = conflicts.singleOrNull()
                showConflictList = conflicts.size > 1
            }
        }
    }
    saved?.let { (summary, result) ->
        val message = if (result.deliveries.isEmpty()) null else {
            val keys = remember(result.deliveries) { result.deliveries.toHashSet() }
            val watched by remember(database) {
                database.syncDao().observeConflictDelivery()
            }.collectAsStateWithLifecycle(initialValue = emptyList())
            val states = watched.filter { it.recordId in keys }.map { it.deliveryState }
            when {
                states.size == result.deliveries.size && states.all { it == ConflictDeliveryState.SENT } ->
                    "Решение отправлено в облако."
                ConflictDeliveryState.MANUAL in states || ConflictDeliveryState.REPLACED in states ->
                    "Отправка не завершена. Проверьте синхронизацию."
                ConflictDeliveryState.RETRY in states ->
                    "Нет подтверждения отправки. PocketHub попробует ещё раз."
                !result.jobQueued -> "Отправка не запущена. Можно синхронизировать вручную."
                else -> "Ожидает отправки в облако."
            }
        }
        Text(
            listOfNotNull(summary, message,
                if (!result.alarmsReconciled) "Не удалось сразу обновить будильники." else null).joinToString(" "),
            modifier = Modifier.fillMaxWidth().testTag("sync-conflict-result")
                .semantics { liveRegion = LiveRegionMode.Polite },
            style = MaterialTheme.typography.bodySmall
        )
    }
    if (showConflictList && conflicts.isNotEmpty()) {
        AlertDialog(
            onDismissRequest = { showConflictList = false },
            title = { Text(if (conflicts.any { it.historicalActions != null }) "Срабатывания требуют проверки" else "Выберите конфликт") },
            text = {
                LazyColumn(Modifier.fillMaxWidth()) {
                    items(conflicts, key = { "${it.kind}:${it.recordId}" }) { item ->
                        TextButton(
                            modifier = Modifier.fillMaxWidth(),
                            onClick = {
                                if (showConflictList && !busy && item in conflicts) {
                                    activeConflict = item
                                    showConflictList = false
                                }
                            }
                        ) {
                            Column(Modifier.fillMaxWidth()) {
                                Text(item.title, style = MaterialTheme.typography.titleSmall)
                                Text(item.original, style = MaterialTheme.typography.bodyMedium)
                                if (item.historicalActions != null) Text("Прежний срок · завершение не подтверждено",style=MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showConflictList = false }) { Text("Закрыть") }
            }
        )
    }
    activeConflict?.let { conflict ->
        SyncConflictDialog(
            conflict = conflict,
            busy = busy,
            feedback = feedback,
            progress = progress,
            onResolve = { keepLocal -> resolveConflict(conflict, keepLocal) },
            onResolveHistorical = { variant -> resolveConflict(conflict,variant==null,variant) },
            onDismiss = { if (!busy) activeConflict = null }
        )
    }
}
