package dev.mishakov.pockethub.ui.settings

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.mishakov.pockethub.sync.ConflictKind
import dev.mishakov.pockethub.sync.SeriesConflictCodec
import dev.mishakov.pockethub.sync.SyncConflictView
import dev.mishakov.pockethub.sync.ConflictProgress
import dev.mishakov.pockethub.sync.ReminderSyncCodec
import dev.mishakov.pockethub.data.ReminderEntity
import dev.mishakov.pockethub.data.ReminderOccurrenceEntity
import dev.mishakov.pockethub.model.OccurrenceState
import dev.mishakov.pockethub.model.ReminderDates
import dev.mishakov.pockethub.ui.rememberReminderTime
import dev.mishakov.pockethub.ui.theme.HubIcon
import dev.mishakov.pockethub.ui.theme.OutlineIcon
import java.time.Duration
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

private data class VersionValue(val field: String, val value: String)
private data class VersionPair(val local: List<VersionValue>, val cloud: List<VersionValue>)

@Composable
internal fun SyncConflictDialog(
    conflict: SyncConflictView,
    busy: Boolean,
    onResolve: (Boolean) -> Unit,
    onDismiss: () -> Unit,
    feedback: String? = null,
    modifier: Modifier = Modifier,
    progress: ConflictProgress = ConflictProgress.APPLYING
) {
    val occurrence = conflict.kind == ConflictKind.OCCURRENCE
    val queuedDeletion = conflict.series?.kind == SeriesConflictCodec.QUEUED_DELETE
    val deletion = conflict.series?.kind == SeriesConflictCodec.DELETE
    val localAvailable = !queuedDeletion
    val cloudAvailable = !conflict.deletionBlocked
    var selected by remember(conflict) { mutableStateOf<Boolean?>(null) }
    var expanded by remember(conflict) { mutableStateOf(false) }
    val scroll = rememberScrollState()
    val now = rememberReminderTime(conflict)
    val pair = versionPair(conflict, now)
    val selectedValid = selected == true && localAvailable || selected == false && cloudAvailable
    LaunchedEffect(conflict, feedback) {
        if (feedback != null) selected = null
        scroll.scrollTo(0)
    }
    Dialog(onDismissRequest = { if (!busy) onDismiss() },
        properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                .then(modifier).widthIn(max = 560.dp).fillMaxWidth(),
            shape = MaterialTheme.shapes.large,
            color = MaterialTheme.colorScheme.surfaceContainerHigh
        ) {
            Column {
                if (busy) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text(
                        when (progress) {
                            ConflictProgress.WAITING -> "Ждём завершения другого обмена…"
                            ConflictProgress.CHECKING -> "Проверяем изменения в облаке…"
                            ConflictProgress.APPLYING -> "Сохраняем решение на телефоне…"
                        },
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp)
                            .semantics { liveRegion = LiveRegionMode.Polite },
                        style = MaterialTheme.typography.titleSmall
                    )
                }
                Column(
                    Modifier.weight(1f, fill = false).verticalScroll(scroll).padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (!busy && feedback != null) Text(feedback,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        color = MaterialTheme.colorScheme.error)
                    Text(if (occurrence) "Конфликт срабатывания" else "Конфликт напоминания",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(conflict.title,
                        modifier = Modifier.testTag("sync-conflict-title").semantics { heading() },
                        style = MaterialTheme.typography.titleLarge)
                    Text(if (occurrence) "Выберите действие для этого срабатывания." else conflict.original,
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        VersionBlock("На этом устройстве", pair.local, true, selected == true,
                            !busy && localAvailable,
                            if (!localAvailable) "Удаление не подтверждено облаком. Его нельзя продолжить из этого окна." else null
                        ) { selected = true }
                        VersionBlock("В облаке", pair.cloud, false, selected == false,
                            !busy && cloudAvailable,
                            if (!cloudAvailable) conflict.cloudUnavailableReason
                                ?: "Сейчас нельзя безопасно заменить местный срок. Оставьте местный вариант или решите позже и проверьте обмен." else null
                        ) { selected = false }
                    }
                    if (deletion && selected != null) Text(
                        if (selected == true) "Напоминание останется только на этом устройстве и больше не будет синхронизироваться."
                        else "Напоминание будет удалено на всех устройствах.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant
                    ) else if (queuedDeletion) Text("Облачная версия восстановит напоминание и его срабатывания.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    else if (conflict.series?.kind == SeriesConflictCodec.SCHEDULE && selected != null) Text(
                        if (selected == false) "Будет применён срок из облака. Несовместимые открытые срабатывания будут отменены."
                        else "Останется срок на этом устройстве; он будет отправлен в облако.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    else if (conflict.series?.kind == SeriesConflictCodec.FIELDS) Text(
                        "Независимые правки сохранятся.", style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    TextButton(onClick = { expanded = !expanded }, enabled = !busy,
                        modifier = Modifier.testTag("sync-conflict-details")) {
                        OutlineIcon(if (expanded) HubIcon.UP else HubIcon.CHEVRON, size = 16.dp)
                        Text(if (expanded) "Скрыть подробности" else "Подробнее")
                    }
                    if (expanded) Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        val style = MaterialTheme.typography.bodySmall
                        if (occurrence) {
                            Text("По расписанию · ${conflict.original}", style = style)
                            Text("Изменено на телефоне · ${conflict.localChanged}", style = style)
                            Text("Изменено в облаке · ${conflict.remoteChanged}", style = style)
                        }
                        Text("Другое устройство · ${conflict.device}", style = style)
                        Text("Обнаружено · ${conflict.detected}", style = style)
                        Text(conflict.consequence, style = style)
                    }
                    // The same single scroll range keeps actions reachable in
                    // a narrow dialog, landscape, and large system font sizes.
                    Button(enabled = !busy && selectedValid, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .testTag("sync-conflict-apply"), onClick = {
                            val choice = selected
                            if (choice != null && selectedValid && !busy) onResolve(choice)
                        }) { Text("Применить") }
                    TextButton(enabled = !busy, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .testTag("sync-conflict-later"), onClick = onDismiss) { Text("Решить позже") }
                }
            }
        }
    }
}

@Composable
private fun VersionBlock(label: String, values: List<VersionValue>, local: Boolean, selected: Boolean,
    enabled: Boolean, reason: String?, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth().testTag(if (local) "sync-conflict-keep" else "sync-conflict-accept")
            .selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = onClick),
        shape = MaterialTheme.shapes.medium,
        color = if (selected) colors.primaryContainer else colors.surface,
        border = BorderStroke(if (selected) 2.dp else 1.dp, if (selected) colors.primary else colors.outlineVariant)
    ) {
        Row(Modifier.heightIn(min = 48.dp).padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            RadioButton(selected = selected, onClick = null, enabled = enabled)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(label, style = MaterialTheme.typography.titleSmall,
                    color = if (selected) colors.onPrimaryContainer else colors.onSurface)
                for (value in values) {
                    Text(value.field, style = MaterialTheme.typography.labelSmall,
                        color = colors.onSurfaceVariant)
                    Text(value.value, style = MaterialTheme.typography.bodyMedium,
                        color = if (selected) colors.onPrimaryContainer else colors.onSurface)
                }
                reason?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = colors.error) }
            }
        }
    }
}

private fun versionPair(conflict: SyncConflictView, now: ZonedDateTime): VersionPair {
    val local = mutableListOf<VersionValue>()
    val cloud = mutableListOf<VersionValue>()
    fun difference(label: String, a: String, b: String) {
        if (a != b) { local.add(VersionValue(label,a)); cloud.add(VersionValue(label,b)) }
    }
    fun fallback() = VersionPair(listOf(VersionValue("Состояние",conflict.local)),listOf(VersionValue("Состояние",conflict.remote)))
    if (conflict.kind == ConflictKind.OCCURRENCE) {
        val a = conflict.localAction
        val b = conflict.remoteAction
        fun state(action: ReminderOccurrenceEntity?, fallback: String) = when (action?.stateValue()) {
            OccurrenceState.COMPLETED -> "Выполнено"
            OccurrenceState.SKIPPED -> "Пропущено"
            OccurrenceState.SNOOZED -> "Отложено"
            OccurrenceState.MOVED -> "Перенесено"
            null -> fallback.replaceFirstChar { it.uppercase() }
        }
        difference("Действие",state(a,conflict.local),state(b,conflict.remote))
        fun term(action: ReminderOccurrenceEntity?): String {
            if (action?.stateValue()?.isDeliverable != true) return "—"
            return occurrenceChoice(action,"—",now).detail ?: "—"
        }
        difference("Срок",term(a),term(b))
    } else {
        val series = conflict.series ?: return fallback()
        if (series.kind == SeriesConflictCodec.DELETE || series.kind == SeriesConflictCodec.QUEUED_DELETE) return fallback()
        fun decode(payload: String?) = payload?.let { runCatching { ReminderSyncCodec.decode(conflict.recordId,it) }.getOrNull() }
        val a = decode(series.localPayload) ?: return fallback()
        val b = decode(series.remotePayload) ?: return fallback()
        fun type(item: ReminderEntity) = if (item.kind == "inbox") "Inbox" else "По расписанию"
        fun date(item: ReminderEntity) = item.dueLocal?.let { ReminderDates.parseStorage(it)?.format(fullTime) } ?: "Без срока"
        fun repeat(item: ReminderEntity) = when (item.repeat) {
            "daily" -> "Ежедневно"
            "weekly" -> "Еженедельно"
            "monthly" -> "Ежемесячно"
            "yearly" -> "Ежегодно"
            "hourly" -> "Почасовое"
            "weekdays" -> "По будням"
            "weekends" -> "По выходным"
            "custom_weekdays" -> "По дням недели"
            else -> "Одноразовое"
        }
        fun week(item: ReminderEntity): String {
            val flags = item.repeatWeekdays ?: return "—"
            return listOf("Пн","Вт","Ср","Чт","Пт","Сб","Вс").filterIndexed { index,_ -> flags and (1 shl index) != 0 }.joinToString(", ").ifEmpty { "—" }
        }
        fun quiet(item: ReminderEntity) = if (item.quietStartHour == null || item.quietEndHour == null) "Выключены"
            else "%02d:00–%02d:00".format(item.quietStartHour,item.quietEndHour)
        difference("Название",a.title,b.title)
        difference("Тип",type(a),type(b))
        difference("Срок",date(a),date(b))
        difference("Повторение",repeat(a),repeat(b))
        difference("Интервал",a.hourInterval?.let { "$it ч" } ?: "—",b.hourInterval?.let { "$it ч" } ?: "—")
        difference("Дни недели",week(a),week(b))
        difference("День месяца",a.repeatDay?.toString() ?: "—",b.repeatDay?.toString() ?: "—")
        difference("Месяц",a.repeatMonth?.toString() ?: "—",b.repeatMonth?.toString() ?: "—")
        difference("Тихие часы",quiet(a),quiet(b))
        difference("Активность",if (a.explicitlyActive) "Включено" else "Выключено",if (b.explicitlyActive) "Включено" else "Выключено")
    }
    return if (local.isEmpty()) fallback() else VersionPair(local,cloud)
}

internal data class OccurrenceChoice(val title: String, val detail: String? = null, val overdue: Boolean = false)

private val clockTime = DateTimeFormatter.ofPattern("HH:mm")
private val fullTime = DateTimeFormatter.ofPattern("d MMMM yyyy, HH:mm", Locale.forLanguageTag("ru-RU"))

internal fun occurrenceChoice(
    action: ReminderOccurrenceEntity?,
    fallback: String,
    now: ZonedDateTime
): OccurrenceChoice {
    val state = action?.stateValue() ?: return OccurrenceChoice(fallback.replaceFirstChar { it.uppercase() })
    when (state) {
        OccurrenceState.COMPLETED -> return OccurrenceChoice("Отметить выполненным")
        OccurrenceState.SKIPPED -> return OccurrenceChoice("Пропустить это напоминание")
        else -> Unit
    }
    val due = action.effectiveDateTime()?.atZone(now.zone) ?: return OccurrenceChoice(fallback)
    val today = due.toLocalDate() == now.toLocalDate()
    val time = due.format(if (today) clockTime else fullTime)
    if (!due.isAfter(now)) {
        val detail = if (today) "срок прошёл в $time" else "срок прошёл · $time"
        val title = if (state == OccurrenceState.MOVED) "Сохранить перенос" else "Вернуть в просроченные"
        return OccurrenceChoice(title, detail, overdue = true)
    }
    if (state == OccurrenceState.MOVED) return OccurrenceChoice("Сохранить перенос", "на $time")
    // The chosen deadline stays fixed. Never restart the original snooze interval.
    val minutes = Duration.between(now.withSecond(0).withNano(0), due).toMinutes()
    val title = when (minutes) {
        60L -> "Оставить отсрочку на час"
        in 1L..59L -> "Оставить отсрочку на $minutes мин"
        else -> "Оставить отсрочку"
    }
    return OccurrenceChoice(title, "до $time")
}
