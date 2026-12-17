package dev.mishakov.pockethub.ui.workout

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import dev.mishakov.pockethub.ui.theme.HubIcon
import dev.mishakov.pockethub.ui.theme.HubSpacing
import dev.mishakov.pockethub.ui.theme.OutlineIcon
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** Never shorten the pane name. Keep each target at 48 dp even with enlarged system text. */
@Composable
internal fun WorkoutHistoryHeader(
    title: String,
    enabled: Boolean,
    onBack: () -> Unit,
    onIdentity: () -> Unit,
    cloud: @Composable () -> Unit
) {
    var menu by remember { mutableStateOf(false) }
    val measure = rememberTextMeasurer()
    val large = MaterialTheme.typography.titleLarge
    val compact = MaterialTheme.typography.titleMedium
    BoxWithConstraints(Modifier.fillMaxWidth().semantics { paneTitle = title }) {
        val room = constraints.maxWidth - with(LocalDensity.current) { 3 * 48.dp.roundToPx() + 12.dp.roundToPx() }
        val fits = measure.measure(AnnotatedString(title), style = large, softWrap = false).size.width <= room
        val stacked = !fits && title.split(' ').any {
            measure.measure(AnnotatedString(it), style = compact, softWrap = false).size.width > room
        }
        val titleModifier = Modifier.testTag("workout-heading").semantics { heading() }
        Column {
            Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onBack, modifier = Modifier.size(48.dp)) { OutlineIcon(HubIcon.BACK, "Назад") }
                if (stacked) Spacer(Modifier.weight(1f))
                else Text(title, Modifier.weight(1f).padding(start = 4.dp).then(titleModifier),
                    style = if (fits) large else compact)
                cloud()
                Box {
                    IconButton(onClick = { menu = true }, enabled = enabled,
                        modifier = Modifier.size(48.dp).testTag("workout-more")) {
                        OutlineIcon(HubIcon.MORE_VERTICAL, "Меню дневника")
                    }
                    DropdownMenu(expanded = menu && enabled, onDismissRequest = { menu = false }) {
                        DropdownMenuItem(
                            text = { Text("Связи упражнений") },
                            modifier = Modifier.testTag("workout-exercise-identity"),
                            onClick = { menu = false; onIdentity() }
                        )
                    }
                }
            }
            if (stacked) Text(title, Modifier.padding(horizontal = HubSpacing.page).then(titleModifier), style = compact)
        }
    }
}

internal enum class JournalCloud(val label: String, val icon: HubIcon?) {
    CHECKING("Проверяем состояние…", null),
    RUNNING("Идёт синхронизация…", null),
    OFF("Синхронизация выключена", HubIcon.CLOUD_OFF),
    UNAVAILABLE("Облако недоступно", HubIcon.CLOUD_OFF),
    ERROR("Ошибка синхронизации", HubIcon.CLOUD_ALERT),
    CONFLICT("Нужно выбрать версию", HubIcon.CLOUD_ALERT),
    PENDING("Есть неотправленные изменения", HubIcon.CLOUD_ALERT),
    DONE("Синхронизация завершена", HubIcon.CLOUD_CHECK)
}

@Composable
internal fun WorkoutCloudButton(status: JournalCloud, enabled: Boolean, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    IconButton(enabled = enabled, onClick = onClick,
        modifier = Modifier.size(48.dp).testTag("workout-cloud").semantics {
            contentDescription = "Облако дневника"
            stateDescription = status.label
        }) {
        if (status.icon == null) {
            CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
        } else {
            OutlineIcon(status.icon, color = when (status.icon) {
                HubIcon.CLOUD_ALERT -> colors.error
                HubIcon.CLOUD_CHECK -> colors.primary
                else -> colors.onSurfaceVariant
            })
        }
    }
}

@Composable
internal fun WorkoutCloudDetails(
    status: JournalCloud,
    lastExchange: Long?,
    message: String?,
    conflictCount: Int,
    canRefresh: Boolean,
    onRefresh: () -> Unit,
    onConflict: () -> Unit,
    onSettings: () -> Unit,
    onDismiss: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    Dialog(onDismissRequest = onDismiss) {
        Surface(shape = MaterialTheme.shapes.large, color = colors.surface) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Облако дневника", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    IconButton(onClick = onDismiss) { OutlineIcon(HubIcon.CLOSE, "Закрыть") }
                }
                Text(status.label, Modifier.testTag("workout-cloud-status"),
                    style = MaterialTheme.typography.bodyLarge)
                if (lastExchange != null) {
                    val time = DateTimeFormatter.ofPattern("dd.MM.yyyy, HH:mm")
                        .withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(lastExchange))
                    Text("Последняя успешная синхронизация: $time", Modifier.testTag("workout-last-sync"),
                        style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                }
                if (message != null) Text(message, Modifier.testTag("workout-sync-message"),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (status == JournalCloud.ERROR || status == JournalCloud.UNAVAILABLE)
                        colors.error else colors.onSurfaceVariant)
                if (conflictCount > 0) TextButton(onClick = onConflict, enabled = canRefresh,
                    modifier = Modifier.fillMaxWidth().testTag("workout-conflicts")) {
                    Text("Конфликты: $conflictCount", color = colors.error)
                }
                TextButton(onClick = onRefresh, enabled = canRefresh,
                    modifier = Modifier.fillMaxWidth().testTag("workout-sync-now")) {
                    Text("Обновить")
                }
                TextButton(onClick = onSettings, enabled = status != JournalCloud.RUNNING,
                    modifier = Modifier.fillMaxWidth().testTag("workout-cloud-settings")) {
                    Text("Настройки облака")
                }
            }
        }
    }
}
