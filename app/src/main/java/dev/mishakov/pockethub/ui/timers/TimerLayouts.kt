package dev.mishakov.pockethub.ui.timers

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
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
    val primary = when (session.phase) {
        TimerPhase.WORK -> current
        else -> next
    } ?: return
    val secondary = if (session.phase == TimerPhase.WORK) next else null
    val primaryLabel = if (session.phase == TimerPhase.WORK) "Сейчас" else "Далее"
    HubCard(Modifier.fillMaxWidth().testTag("tabata-wide-exercises")) {
        Column(
            Modifier.padding(horizontal = HubSpacing.card, vertical = 18.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                "Упражнения",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                primaryLabel,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.secondary
            )
            Text(
                primary,
                modifier = Modifier.testTag("tabata-wide-current"),
                fontSize = 40.sp,
                lineHeight = 44.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis
            )
            if (secondary != null) {
                Text(
                    "Далее",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp)
                )
                Text(
                    secondary,
                    modifier = Modifier.testTag("tabata-wide-next"),
                    fontSize = 30.sp,
                    lineHeight = 34.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            } else if (session.phase == TimerPhase.WORK) {
                Text(
                    if (session.round >= config.rounds && session.cycle >= config.cycles) {
                        "Последний раунд тренировки"
                    } else {
                        "Следующее упражнение не задано"
                    },
                    fontSize = 15.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 4.dp)
                )
            }
            Text(
                "Раунд ${session.round}/${config.rounds} · Цикл ${session.cycle}/${config.cycles}",
                fontSize = 15.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Start,
                modifier = Modifier.padding(top = 4.dp)
            )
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
