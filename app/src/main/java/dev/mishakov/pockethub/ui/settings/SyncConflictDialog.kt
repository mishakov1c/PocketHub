package dev.mishakov.pockethub.ui.settings

import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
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
    val deletion = conflict.series?.kind == SeriesConflictCodec.DELETE
    val scroll = rememberScrollState()
    LaunchedEffect(conflict, feedback) {
        if (feedback != null) scroll.scrollTo(0)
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
                    Text(
                        if (conflict.kind == ConflictKind.SERIES) "Конфликт напоминания" else "Конфликт действий",
                        modifier = Modifier.semantics { heading() },
                        style = MaterialTheme.typography.titleLarge
                    )
                    if (!busy && feedback != null) {
                        Text(
                            feedback,
                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                    Text(conflict.title, style = MaterialTheme.typography.titleSmall)
                    Text(conflict.original)
                    if (deletion) {
                        Text("На этом устройстве: ${conflict.local}")
                        Text("В облаке: ${conflict.remote}")
                    } else if (conflict.kind == ConflictKind.OCCURRENCE) {
                        Text("Изменено на телефоне · ${conflict.localChanged}", style = MaterialTheme.typography.bodySmall)
                        Text("Изменено в облаке · ${conflict.remoteChanged}", style = MaterialTheme.typography.bodySmall)
                    }
                    Text("Другое устройство: ${conflict.device}")
                    Text("Обнаружено: ${conflict.detected}", style = MaterialTheme.typography.bodySmall)
                    Text(conflict.consequence, style = MaterialTheme.typography.bodySmall)
                    OutlinedButton(
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth().testTag("sync-conflict-keep"),
                        onClick = { onResolve(true) }
                    ) {
                        Text(if (deletion) "Оставить здесь" else "Оставить · телефон\n${conflict.local}", textAlign = TextAlign.Center)
                    }
                    OutlinedButton(
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth().testTag("sync-conflict-accept"),
                        onClick = { onResolve(false) }
                    ) {
                        Text(if (deletion) "Принять удаление" else "Принять · облако\n${conflict.remote}", textAlign = TextAlign.Center)
                    }
                    TextButton(
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth().testTag("sync-conflict-later"),
                        onClick = onDismiss
                    ) { Text("Решить позже") }
                }
            }
        }
    }
}
