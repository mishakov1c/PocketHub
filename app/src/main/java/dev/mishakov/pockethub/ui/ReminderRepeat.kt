package dev.mishakov.pockethub.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import dev.mishakov.pockethub.data.ReminderEntity
import dev.mishakov.pockethub.model.RepeatRule
import dev.mishakov.pockethub.ui.theme.HubIcon
import dev.mishakov.pockethub.ui.theme.OutlineIcon

internal data class ReminderRepeat(val short: String, val full: String = short) {
    val description get() = "Повтор: $full"
}

// Recurrence belongs to the series; moving, snoozing or closing one slot does not change it.
internal fun ReminderEntity.repeatLabel(): ReminderRepeat? {
    val rule = RepeatRule.fromKey(repeat)
    return when (rule) {
        RepeatRule.ONCE -> null
        RepeatRule.HOURLY -> {
            val label = hourInterval?.let { if (it == 1) "Каждый час" else "Каждые $it ч" } ?: rule.title
            val full = if (quietStartHour != null && quietEndHour != null) {
                "$label · Тихие часы ${quietHourLabel(quietStartHour)}–${quietHourLabel(quietEndHour)}"
            } else label
            ReminderRepeat(label, full)
        }
        RepeatRule.CUSTOM_WEEKDAYS -> ReminderRepeat(weekdayLabels.filterIndexed { index, _ ->
            ((repeatWeekdays ?: 0) and (1 shl index)) != 0
        }.joinToString(", ").ifEmpty { rule.title })
        else -> ReminderRepeat(rule.title)
    }
}

internal fun ReminderEntity.scheduleSummary() = repeatLabel()?.description ?: RepeatRule.ONCE.title

@Composable
internal fun ReminderTimeLine(time: String, repeat: ReminderRepeat?, color: Color, onHome: Boolean = false, timeColor: Color? = null) {
    val style = if (onHome) MaterialTheme.typography.bodySmall else MaterialTheme.typography.bodyMedium
    if (repeat == null) {
        Text(time, style = style, color = timeColor ?: color)
        return
    }
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        // Expose the rule as a state of the existing row. A separate contentDescription
        // on a merged clickable node can mask the reminder title and time in TalkBack.
        Box(Modifier.testTag("reminder-repeat").semantics { stateDescription = repeat.description }) {
            OutlineIcon(HubIcon.REPEAT, size = 16.dp, color = MaterialTheme.colorScheme.primary)
        }
        Text(buildAnnotatedString {
            withStyle(SpanStyle(color = timeColor ?: color)) { append(time) }
            if (onHome) append(" · ${repeat.short}")
        }, style = style, color = color)
    }
}
