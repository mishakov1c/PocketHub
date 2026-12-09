package dev.mishakov.pockethub.ui.timers

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.mishakov.pockethub.model.timers.TabataConfig
import dev.mishakov.pockethub.model.timers.TimerPhase
import dev.mishakov.pockethub.model.timers.TimerSession
import dev.mishakov.pockethub.ui.theme.HubCard
import dev.mishakov.pockethub.ui.theme.HubIcon
import dev.mishakov.pockethub.ui.theme.HubSpacing
import dev.mishakov.pockethub.ui.theme.OutlineIcon

/**
 * Tablet/landscape column next to the ring. Shows the current exercise while working and
 * the next one as the primary line during rest, following the agreed mock-up sizes.
 */
@Composable
internal fun WideExercisePanel(session: TimerSession, config: TabataConfig) {
    val current = session.currentLabel()
    val next = when (session.phase) {
        TimerPhase.WORK -> when {
            session.round < config.rounds -> config.nameForWorkRound(session.round + 1)
            session.cycle < config.cycles -> config.nameForWorkRound(1)
            else -> null
        }
        else -> session.nextLabel()
    }
    if (current == null && next == null) return
    BoxWithConstraints(Modifier.fillMaxWidth().testTag("tabata-wide-exercises")) {
        val currentSize = (maxWidth.value * 0.12f).coerceIn(22f, 52f)
        val nextSize = (maxWidth.value * 0.09f).coerceIn(18f, 39f)
        val showCurrent = session.phase == TimerPhase.WORK && current != null
        Column(
            verticalArrangement = Arrangement.spacedBy(HubSpacing.gap)
        ) {
            if (showCurrent) ExerciseCard("Сейчас", current, currentSize, "tabata-wide-current")
            next?.let { ExerciseCard("Далее", it, if (showCurrent) nextSize else currentSize, "tabata-wide-next") }
        }
    }
}

@Composable
private fun ExerciseCard(label: String, exercise: String, size: Float, tag: String) {
    HubCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(HubSpacing.card), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(label, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.secondary)
            Text(exercise, Modifier.testTag(tag), fontSize = size.sp, lineHeight = (size * 1.16f).sp,
                fontWeight = FontWeight.SemiBold)
        }
    }
}

/** Settings card that folds away while a workout is running on a wide screen. */
@Composable
internal fun CollapsibleSettingsCard(
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    content: @Composable () -> Unit
) {
    HubCard(Modifier.fillMaxWidth()) {
        Column {
            Row(
                Modifier.fillMaxWidth().clickable { onExpandedChange(!expanded) }
                    .testTag("timer-settings-toggle")
                    .padding(horizontal = HubSpacing.card, vertical = 13.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "Настройки",
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.weight(1f)
                )
                Box(Modifier.graphicsLayer { rotationZ = if (expanded) 90f else 0f }) {
                    OutlineIcon(
                        HubIcon.CHEVRON,
                        if (expanded) "Свернуть настройки" else "Развернуть настройки",
                        size = 20.dp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            if (expanded) content()
        }
    }
}
