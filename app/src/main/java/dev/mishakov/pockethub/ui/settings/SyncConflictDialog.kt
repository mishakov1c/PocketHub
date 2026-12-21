package dev.mishakov.pockethub.ui.settings

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import dev.mishakov.pockethub.sync.ConflictKind
import dev.mishakov.pockethub.sync.SeriesConflictCodec
import dev.mishakov.pockethub.sync.SyncConflictView
import dev.mishakov.pockethub.sync.ConflictProgress
import dev.mishakov.pockethub.data.ReminderOccurrenceEntity
import dev.mishakov.pockethub.model.OccurrenceState
import dev.mishakov.pockethub.ui.rememberReminderTime
import dev.mishakov.pockethub.ui.theme.HubIcon
import dev.mishakov.pockethub.ui.theme.LocalHubDark
import dev.mishakov.pockethub.ui.theme.OutlineIcon
import java.time.Duration
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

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
    val scroll = rememberScrollState()
    LaunchedEffect(conflict, feedback) {
        scroll.scrollTo(0)
    }
    Dialog(onDismissRequest = { if (!busy) onDismiss() }) {
        Surface(
            modifier = modifier.widthIn(max = 560.dp).fillMaxWidth(),
            shape = MaterialTheme.shapes.extraLarge,
            color = MaterialTheme.colorScheme.surfaceContainerHigh
        ) {
            Column {
                // Stay visible even when the user selected an action at the end of a long dialog.
                if (busy) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text(
                        when (progress) {
                            ConflictProgress.WAITING -> "Ждём завершения другого обмена…"
                            ConflictProgress.CHECKING -> "Проверяем изменения в облаке…"
                            ConflictProgress.APPLYING -> "Сохраняем решение на телефоне…"
                        },
                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp)
                            .semantics { liveRegion = LiveRegionMode.Polite },
                        style = MaterialTheme.typography.titleSmall
                    )
                }
                // The title, details and all three choices share a single scroll range.
                // A fixed AlertDialog button row can exceed the viewport at large font scales.
                Column(
                    Modifier.weight(1f, fill = false).verticalScroll(scroll).padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (!busy && feedback != null) {
                        Text(
                            feedback,
                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                    Text(
                        if (occurrence) conflict.title else "Конфликт напоминания",
                        modifier = Modifier.testTag("sync-conflict-title").semantics { heading() },
                        style = MaterialTheme.typography.titleLarge
                    )
                    if (occurrence) {
                        OccurrenceChoices(conflict, busy, onResolve, onDismiss)
                    } else {
                        SeriesChoices(conflict, busy, onResolve)
                        LaterButton(busy, onDismiss, Modifier.fillMaxWidth())
                    }
                }
            }
        }
    }
}

@Composable
private fun LaterButton(busy: Boolean, onDismiss: () -> Unit, modifier: Modifier = Modifier) {
    TextButton(enabled = !busy, modifier = modifier.testTag("sync-conflict-later"), onClick = onDismiss) {
        Text("Решить позже")
    }
}

@Composable
private fun SeriesChoices(conflict: SyncConflictView, busy: Boolean, onResolve: (Boolean) -> Unit) {
    val deletion = conflict.series?.kind == SeriesConflictCodec.DELETE
    val queuedDeletion = conflict.series?.kind == SeriesConflictCodec.QUEUED_DELETE
    Text(conflict.title, style = MaterialTheme.typography.titleSmall)
    Text(conflict.original)
    if (deletion || queuedDeletion) {
        Text("На этом устройстве: ${conflict.local}")
        Text("В облаке: ${conflict.remote}")
    }
    Text("Другое устройство: ${conflict.device}")
    Text("Обнаружено: ${conflict.detected}", style = MaterialTheme.typography.bodySmall)
    Text(conflict.consequence, style = MaterialTheme.typography.bodySmall)
    if (!queuedDeletion) OutlinedButton(
        enabled = !busy,
        modifier = Modifier.fillMaxWidth().testTag("sync-conflict-keep"),
        onClick = { onResolve(true) }
    ) {
        Text(if (deletion) "Оставить здесь" else "Оставить · телефон\n${conflict.local}", textAlign = TextAlign.Center)
    }
    OutlinedButton(
        enabled = !busy && !conflict.deletionBlocked,
        modifier = Modifier.fillMaxWidth().testTag("sync-conflict-accept"),
        onClick = { onResolve(false) }
    ) {
        Text(if (queuedDeletion) "Отменить удаление и восстановить из облака"
            else if (deletion) "Принять удаление" else "Принять · облако\n${conflict.remote}", textAlign = TextAlign.Center)
    }
}

@Composable
private fun OccurrenceChoices(
    conflict: SyncConflictView,
    busy: Boolean,
    onResolve: (Boolean) -> Unit,
    onDismiss: () -> Unit
) {
    var expanded by remember(conflict) { mutableStateOf(false) }
    val now = rememberReminderTime(conflict)
    val snoozes = conflict.localAction?.stateValue() == OccurrenceState.SNOOZED &&
        conflict.remoteAction?.stateValue() == OccurrenceState.SNOOZED
    Text(
        if (snoozes) "На телефоне и в облаке разные отсрочки. Какую оставить?"
        else "На телефоне и в облаке разные действия. Какое оставить?",
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
    ConflictOption(occurrenceChoice(conflict.localAction, conflict.local, now), true, busy) { onResolve(true) }
    ConflictOption(occurrenceChoice(conflict.remoteAction, conflict.remote, now), false, busy) { onResolve(false) }
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        TextButton(onClick = { expanded = !expanded }, enabled = !busy) {
            OutlineIcon(if (expanded) HubIcon.UP else HubIcon.CHEVRON, size = 16.dp)
            Text(if (expanded) "Скрыть подробности" else "Подробности")
        }
        LaterButton(busy, onDismiss)
    }
    if (expanded) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            val style = MaterialTheme.typography.bodySmall
            Text("По расписанию · ${conflict.original}", style = style)
            Text("Изменено на телефоне · ${conflict.localChanged}", style = style)
            Text("Изменено в облаке · ${conflict.remoteChanged}", style = style)
            Text("Другое устройство · ${conflict.device}", style = style)
            Text("Обнаружено · ${conflict.detected}", style = style)
            Text(conflict.consequence, style = style)
        }
    }
}

@Composable
private fun ConflictOption(choice: OccurrenceChoice, local: Boolean, busy: Boolean, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(
        onClick = onClick,
        enabled = !busy,
        modifier = Modifier.fillMaxWidth().semantics { role = Role.Button }.testTag(if (local) "sync-conflict-keep" else "sync-conflict-accept"),
        shape = MaterialTheme.shapes.large,
        color = colors.surface,
        border = BorderStroke(1.dp, colors.outlineVariant)
    ) {
        Row(
            Modifier.padding(horizontal = 12.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            OutlineIcon(if (local) HubIcon.PHONE else HubIcon.CLOUD, color = colors.primary, size = 21.dp)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(choice.title, style = MaterialTheme.typography.titleMedium)
                val source = if (local) "Телефон" else "Облако"
                Text(
                    choice.detail?.let { "$source · $it" } ?: source,
                    style = MaterialTheme.typography.bodySmall,
                    color = when {
                        !choice.overdue -> colors.onSurfaceVariant
                        LocalHubDark.current -> Color(0xFFFFC77B)
                        else -> Color(0xFF865000)
                    }
                )
            }
        }
    }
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
