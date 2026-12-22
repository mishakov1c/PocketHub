package dev.mishakov.pockethub.ui.timers

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.mishakov.pockethub.data.timer.ExerciseNameSize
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
internal fun WideExercisePanel(
    session: TimerSession,
    size: ExerciseNameSize,
    maxNameHeight: Dp = Dp.Infinity,
    compact: Boolean = false,
    showUnnamed: Boolean = false
) {
    val current = session.currentLabel(showUnnamed)
    val next = session.followingWorkLabel(showUnnamed) ?: session.nextLabel(showUnnamed)
    if (current == null && next == null) return
    BoxWithConstraints(Modifier.fillMaxWidth().testTag("tabata-wide-exercises")) {
        val currentSize = (maxWidth.value * 0.12f).coerceIn(22f, 52f)
        val nextSize = (maxWidth.value * 0.09f).coerceIn(18f, 39f)
        Column(
            verticalArrangement = Arrangement.spacedBy(if (compact) 4.dp else HubSpacing.gap)
        ) {
            current?.let {
                ExerciseCard("Сейчас", it, (currentSize * size.scale).sp, "tabata-wide-current", maxNameHeight, compact)
            }
            next?.let {
                val base = if (current == null) currentSize else nextSize
                val height = if (compact && current != null) maxNameHeight * 0.7f else maxNameHeight
                ExerciseCard("Далее", it, (base * size.scale).sp, "tabata-wide-next", height, compact)
            }
        }
    }
}

@Composable
internal fun ExerciseCard(
    label: String, exercise: String, size: TextUnit, tag: String,
    maxNameHeight: Dp = Dp.Infinity, compact: Boolean = false
) {
    HubCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(horizontal = HubSpacing.card, vertical = if (compact) 4.dp else HubSpacing.card),
            verticalArrangement = Arrangement.spacedBy(if (compact) 0.dp else 4.dp)) {
            Text(label, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.secondary)
            ExerciseName(exercise, size, Modifier.fillMaxWidth().heightIn(max = maxNameHeight), tag = tag)
        }
    }
}

@Composable
internal fun ExerciseName(
    name: String,
    size: TextUnit,
    modifier: Modifier,
    textAlign: TextAlign = TextAlign.Start,
    tag: String
) {
    val style = MaterialTheme.typography.headlineSmall.copy(
        color = MaterialTheme.colorScheme.onSurface,
        fontWeight = FontWeight.SemiBold,
        textAlign = textAlign,
        lineHeight = TextUnit.Unspecified
    )
    val measurer = rememberTextMeasurer()
    BoxWithConstraints(modifier = modifier) {
        // Measure with the actual available bounds, and recompute when the
        // selected size changes. Do not reuse an auto-size layout from a previous mode.
        // Use the same fixed width for measuring and rendering. A wrap-content
        // BasicText can round its intrinsic width down and clip centered glyphs.
        val bounds = constraints.copy(
            minWidth = if (constraints.hasBoundedWidth) constraints.maxWidth else 0,
            minHeight = 0
        )
        val fitted = remember(name, size, style, bounds, measurer) {
            fun fits(value: Float): Boolean = !measurer.measure(
                text = name,
                style = style.copy(fontSize = value.sp),
                maxLines = 2,
                constraints = bounds
            ).hasVisualOverflow
            if (fits(size.value)) size else {
                var low = 1f
                var high = size.value
                repeat(12) {
                    val mid = (low + high) / 2f
                    if (fits(mid)) low = mid else high = mid
                }
                low.sp
            }
        }
        BasicText(
            name,
            modifier = Modifier.fillMaxWidth().testTag(tag),
            style = style.copy(fontSize = fitted),
            maxLines = 2
        )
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
