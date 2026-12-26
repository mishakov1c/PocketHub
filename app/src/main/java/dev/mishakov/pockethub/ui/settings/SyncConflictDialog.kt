package dev.mishakov.pockethub.ui.settings

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.mishakov.pockethub.sync.ConflictKind
import dev.mishakov.pockethub.sync.HistoricalOccurrenceVariant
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
    progress: ConflictProgress = ConflictProgress.APPLYING,
    onResolveHistorical: ((HistoricalOccurrenceVariant?) -> Unit)? = null
) {
    val occurrence = conflict.kind == ConflictKind.OCCURRENCE
    val queuedDeletion = conflict.series?.kind == SeriesConflictCodec.QUEUED_DELETE
    val deletion = conflict.series?.kind == SeriesConflictCodec.DELETE
    // A verified conflict always offers both actual versions. Only a stale
    // or unverified version can require refresh after Apply.
    val localAvailable = true
    val cloudAvailable = true
    var selected by remember(conflict) { mutableStateOf<Boolean?>(null) }
    val historical = conflict.historicalActions
    val knownOnly = conflict.snapshot?.unacceptedHistorical == true
    var selectedHistorical by remember(conflict) { mutableStateOf<Int?>(null) }
    var expanded by remember(conflict) { mutableStateOf(false) }
    val scroll = rememberScrollState()
    val now = rememberReminderTime(conflict)
    val pair = versionPair(conflict, now)
    val selectedValid = if (historical != null) selectedHistorical != null else selected == true && localAvailable || selected == false && cloudAvailable
    LaunchedEffect(conflict, feedback) {
        if (feedback != null) { selected = null; selectedHistorical = null }
        scroll.scrollTo(0)
    }
    Dialog(onDismissRequest = { if (!busy) onDismiss() },
        properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                .then(modifier).widthIn(max = 560.dp).fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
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
                    Modifier.weight(1f, fill = false).verticalScroll(scroll).padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    if (!busy && feedback != null) Text(feedback,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        color = MaterialTheme.colorScheme.error)
                    Text(if (historical != null) "Прежнее срабатывание требует проверки" else if (occurrence) "Конфликт срабатывания" else "Конфликт напоминания",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(conflict.title,
                        modifier = Modifier.testTag("sync-conflict-title").semantics { heading() },
                        style = MaterialTheme.typography.titleMedium.copy(fontSize = 20.sp, lineHeight = 24.sp))
                    Text(if (knownOnly) "Исходный срок: ${conflict.original}. Известно закрытое действие, но нет подтверждения его завершения при обмене. Подтвердите действие." else if (historical != null) "Исходный срок: ${conflict.original}. Текущее расписание больше не содержит этот срок, а обмен не подтвердил завершение всех прежних вариантов." else if (occurrence) "Выберите действие для срабатывания." else conflict.original,
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (historical != null) {
                        Column(Modifier.selectableGroup(),verticalArrangement=Arrangement.spacedBy(5.dp)) {
                            VersionBlock(if (knownOnly) "Подтвердить закрытое состояние" else "Сохранить закрытое состояние",listOf(VersionValue("Действие",conflict.local)),
                                true,selectedHistorical==0,!busy,null,tag="sync-historical-closed") { selectedHistorical=0 }
                            historical.forEachIndexed { index, (variant, action) ->
                                val values=listOfNotNull(
                                    VersionValue("Действие",when(action?.stateValue()) {
                                        OccurrenceState.COMPLETED -> "Выполнено"
                                        OccurrenceState.SKIPPED -> "Пропущено"
                                        OccurrenceState.SNOOZED -> "Отложено"
                                        OccurrenceState.MOVED -> "Перенесено"
                                        else -> "Действие отменено"
                                    }),
                                    action?.effectiveLocal?.let { VersionValue("Фактический срок",ReminderDates.formatDisplay(it)) })
                                VersionBlock("Вариант из облака ${index+1}",values,false,selectedHistorical==index+1,
                                    !busy,null,tag="sync-historical-variant-$index") { selectedHistorical=index+1 }
                            }
                            Text(if (knownOnly) "Подтверждение будет отправлено другим устройствам; текущая серия не изменится." else "Будут подтверждены все показанные варианты; текущая серия не изменится.",style=MaterialTheme.typography.bodySmall)
                        }
                    } else {
                        Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                            VersionBlock("На этом устройстве", pair.local, true, selected == true,
                                !busy && localAvailable, null
                            ) { selected = true }
                            VersionBlock("В облаке", pair.cloud, false, selected == false,
                                !busy && cloudAvailable, null
                            ) { selected = false }
                        }
                    }
                    val selectedConsequence = when {
                        historical != null && selectedHistorical != null -> if (selectedHistorical!! > 0 && historical[selectedHistorical!!-1].second?.stateValue()?.isDeliverable == true)
                            "Выбранный срок сохранится отдельно как одноразовое напоминание. Прежний срок закроется; серия не изменится."
                        else "Прежний срок будет закрыт без изменения серии."
                        historical != null -> null
                        occurrence && selected != null && ((selected == true && conflict.detachedLocal) ||
                            (selected == false && conflict.detachedCloud)) ->
                            "Выбранный срок сохранится как отдельное одноразовое напоминание. Старое срабатывание закроется; серия не изменится."
                        occurrence && selected != null && conflict.invalidOccurrence ->
                            "Старое срабатывание закроется. Расписание серии не изменится."
                        deletion && selected == true ->
                            "Местное напоминание восстановится отдельной синхронизируемой записью. Прежнее удаление сохранится."
                        deletion && selected == false -> "Напоминание останется удалённым на всех устройствах."
                        queuedDeletion && selected == true -> "Напоминание будет удалено на всех устройствах."
                        queuedDeletion && selected == false -> "Облачная версия восстановит напоминание; местное удаление отменится."
                        conflict.series?.kind == SeriesConflictCodec.SCHEDULE && selected != null ->
                            "Выбранное расписание будет отправлено всем устройствам. Несовместимые открытые срабатывания отменятся."
                        conflict.series?.kind == SeriesConflictCodec.FIELDS -> "Независимые правки сохранятся."
                        else -> null
                    }
                    selectedConsequence?.let { Text(it, style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    TextButton(onClick = { expanded = !expanded }, enabled = !busy,
                        modifier = Modifier.heightIn(min = 48.dp).testTag("sync-conflict-details"),
                        contentPadding = PaddingValues(horizontal = 0.dp, vertical = 0.dp)) {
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
                    val apply: @Composable (Modifier) -> Unit = { buttonModifier ->
                        Button(enabled = !busy && selectedValid,
                            modifier = buttonModifier.heightIn(min = 48.dp).testTag("sync-conflict-apply"),
                            shape = RoundedCornerShape(10.dp),
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                            onClick = {
                                val choice = selected
                                if (historical != null && selectedValid && !busy) {
                                    val index = requireNotNull(selectedHistorical)
                                    onResolveHistorical?.invoke(if (index == 0) null else historical[index-1].first)
                                } else if (choice != null && selectedValid && !busy) onResolve(choice)
                            }) { Text("Применить") }
                    }
                    val later: @Composable (Modifier) -> Unit = { buttonModifier ->
                        TextButton(enabled = !busy,
                            modifier = buttonModifier.heightIn(min = 48.dp).testTag("sync-conflict-later"),
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp),
                            onClick = onDismiss) { Text("Решить позже") }
                    }
                    BoxWithConstraints(Modifier.fillMaxWidth()) {
                        if (maxWidth >= 240.dp && LocalDensity.current.fontScale <= 1.25f) {
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically) {
                                later(Modifier.weight(1f))
                                apply(Modifier.weight(1f))
                            }
                        } else {
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                apply(Modifier.fillMaxWidth())
                                later(Modifier.fillMaxWidth())
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun VersionBlock(label: String, values: List<VersionValue>, local: Boolean, selected: Boolean,
    enabled: Boolean, reason: String?, tag: String = if (local) "sync-conflict-keep" else "sync-conflict-accept", onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(10.dp)
    Surface(
        modifier = Modifier.fillMaxWidth().clip(shape).testTag(tag)
            .selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = onClick),
        shape = shape,
        color = if (selected) colors.primaryContainer else colors.surface,
        border = BorderStroke(if (selected) 2.dp else 1.dp, if (selected) colors.primary else colors.outlineVariant)
    ) {
        Row(Modifier.heightIn(min = 48.dp).padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            RadioButton(selected = selected, onClick = null, enabled = enabled)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(label, style = MaterialTheme.typography.titleSmall,
                    color = if (selected) colors.onPrimaryContainer else colors.onSurface)
                for (value in values) {
                    // Keep labels and values on the same line when possible;
                    // long text wraps naturally and no data is ellipsized.
                    Text(buildAnnotatedString {
                        withStyle(SpanStyle(color = colors.onSurfaceVariant)) { append(value.field + ": ") }
                        append(value.value)
                    }, style = MaterialTheme.typography.bodyMedium,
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
