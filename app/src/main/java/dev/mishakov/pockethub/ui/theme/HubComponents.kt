package dev.mishakov.pockethub.ui.theme

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.style.TextAlign

internal enum class HubIcon(outline: String) {
    BACK("M19 12H5m7-7-7 7 7 7"),
    CHEVRON("M9 6l6 6-6 6"),
    SETTINGS("M10 3h4l.7 2.7 2 .9 2.5-.8 2 3.4-2 1.9v1.8l2 1.9-2 3.4-2.5-.8-2 .9L14 21h-4l-.7-2.7-2-.9-2.5.8-2-3.4 2-1.9v-1.8l-2-1.9 2-3.4 2.5.8 2-.9ZM15 12a3 3 0 1 1-6 0 3 3 0 1 1 6 0"),
    BELL("M18 8a6 6 0 0 0-12 0c0 7-3 7-3 9h18c0-2-3-2-3-9M10 21h4"),
    TIMER("M21 13a9 9 0 1 1-18 0 9 9 0 1 1 18 0M9 1h6m3 4 2-2m-8 6v4l3 2"),
    CLOCK("M22 12a10 10 0 1 1-20 0 10 10 0 1 1 20 0M12 6v6l4 2"),
    CALENDAR("M3 6h18v14H3zM7 3v5m10-5v5M3 10h18M7 14h.1m4 0h.1m4 0h.1m-8 3h.1m4 0h.1"),
    HOURGLASS("M7 3h10M7 21h10M8 3v4l4 4 4-4V3M8 21v-4l4-4 4 4v4"),
    DUMBBELL("M6.5 7v10M4 9v6m13.5-8v10M20 9v6M8.5 7v10m7-10v10M8.5 12h7"),
    BASKET("M2 9h20M4 9l2 11h12l2-11M6 9l4-6m4 0 4 6M10 13v3m4-3v3"),
    WALLET("M19 8H5a2 2 0 0 1 0-4h13v4M3 6v12a2 2 0 0 0 2 2h15V8h-1M20 12h-5a2 2 0 0 0 0 4h5M16 14h.1"),
    SCAN("M3 8V5a2 2 0 0 1 2-2h3M16 3h3a2 2 0 0 1 2 2v3M21 16v3a2 2 0 0 1-2 2h-3M8 21H5a2 2 0 0 1-2-2v-3M7 8v8M10 8v8M14 8v8M17 8v8"),
    GALLERY("M5 4h14a2 2 0 0 1 2 2v12a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V6a2 2 0 0 1 2-2ZM3 17l5-5 4 4 4-5 5 5M10 8a1 1 0 1 1-2 0 1 1 0 0 1 2 0"),
    COFFEE("M5 9h11v3.5A4.5 4.5 0 0 1 11.5 17H9.5A4.5 4.5 0 0 1 5 12.5V9Zm11 .8h1.8a2.2 2.2 0 0 1 0 4.4H16M4 21h13"),
    REPEAT("M17 3l3 3-3 3M20 6H8a4 4 0 0 0-4 4v1M7 21l-3-3 3-3M4 18h12a4 4 0 0 0 4-4v-1"),
    STAR("M12 2l3 6.4 7 1-5 5 1.2 7-6.2-3.3-6.2 3.3 1.2-7-5-5 7-1Z"),
    CHECK("M21 12a9 9 0 1 1-18 0 9 9 0 1 1 18 0M8 12l3 3 5-6"),
    MINUS("M5 12h14"),
    UP("M6 14l6-6 6 6"),
    DOWN("M6 10l6 6 6-6"),    BRIEFCASE("M3 8h18v11H3zM9 8V5h6v3M3 12h18"),
    LIST("M8 6h13M8 12h13M8 18h13M3.5 6h.01M3.5 12h.01M3.5 18h.01"),
    DRAG("M5 7h14M5 12h14M5 17h14"),
    CLOSE("M6 6l12 12M18 6 6 18"),
    BOOKMARK("M6 3h12v18l-6-4-6 4Z"),
    PAUSE("M9 5v14m6-14v14"),
    PLAY("M8 4l13 8-13 8Z"),
    RESET("M3 11a9 9 0 1 1 2 7M3 5v6h6"),
    EDIT("M4 16l12-12 4 4L8 20H4Zm10-10 4 4"),
    DELETE("M4 7h16M9 7V4h6v3M6 7l1 13h10l1-13M10 10v7m4-7v7"),
    ADD("M12 5v14M5 12h14"),
    MORE_VERTICAL("M12 5v.1M12 12v.1M12 19v.1"),
    PHONE("M7 2h10a2 2 0 0 1 2 2v16a2 2 0 0 1-2 2H7a2 2 0 0 1-2-2V4a2 2 0 0 1 2-2ZM11 18h2"),
    CLOUD("M6 19a5 5 0 0 1-.9-9.9A7 7 0 0 1 18.6 10a4.5 4.5 0 0 1-.6 9Z"),
    CLOUD_CHECK("M6 19a5 5 0 0 1-.9-9.9A7 7 0 0 1 18.6 10a4.5 4.5 0 0 1-.6 9ZM8.8 12.3l2.2 2.2 4.6-4.6"),
    CLOUD_OFF("M3 3l18 18M8 6a7 7 0 0 1 10.6 4 4.5 4.5 0 0 1 2.8 6.6M16 19H6a5 5 0 0 1-.9-9.9l.4-1"),
    CLOUD_ALERT("M6 19a5 5 0 0 1-.9-9.9A7 7 0 0 1 18.6 10a4.5 4.5 0 0 1-.6 9ZM12 9v3M12 15v.1"),
    INFO("M21 12a9 9 0 1 1-18 0 9 9 0 1 1 18 0M12 11v5m0-8v.1"),
    VOLUME("M4 9v6h4l5 4V5L8 9H4M16 8.5a5 5 0 0 1 0 7M18.5 6a8 8 0 0 1 0 12"),
    VOLUME_OFF("M4 9v6h4l5 4V5L8 9H4M16.5 9.5l5 5m0-5-5 5"),
    VIBRATE("M9 5a1 1 0 0 1 1-1h4a1 1 0 0 1 1 1v14a1 1 0 0 1-1 1h-4a1 1 0 0 1-1-1zM5.5 8v8m13-8v8"),
    VIBRATE_OFF("M9 5a1 1 0 0 1 1-1h4a1 1 0 0 1 1 1v14a1 1 0 0 1-1 1h-4a1 1 0 0 1-1-1zM5.5 8v2.5m0 3V16m13-8v2.5m0 3V16M4 4l16 16"),
    EYE("M2 12s3.5-7 10-7 10 7 10 7-3.5 7-10 7-10-7-10-7ZM12 9a3 3 0 1 0 0 6 3 3 0 0 0 0-6"),
    EYE_OFF("M2 12s3.5-7 10-7 10 7 10 7-3.5 7-10 7-10-7-10-7ZM12 9a3 3 0 1 0 0 6 3 3 0 0 0 0-6M4 4l16 16"),
    POMODORO("M12 5a8 8 0 1 0 0 16 8 8 0 0 0 0-16ZM12 5c-1-1.8-3-2.6-5-2 .6 2 2 3.4 4 3.8M12 5c1-1.8 3-2.6 5-2-.6 2-2 3.4-4 3.8M12 5V3.5"),
    TABATA("M7 9v6M4 10.5v3M17 9v6M20 10.5v3M7 12h10"),
    STAR_FILLED("M12 2l3 6.4 7 1-5 5 1.2 7-6.2-3.3-6.2 3.3 1.2-7-5-5 7-1Z"),
    CALENDAR_CLOCK("M9 20H3V5h17v5M7 3v4m9-4v4M3 10h9M22 17a5 5 0 1 1-10 0 5 5 0 0 1 10 0M17 14v3l2 1"),
    ALARM("M20 13a8 8 0 1 1-16 0 8 8 0 1 1 16 0M3 5l3-3m12 0 3 3M5 22l2-3m12 3-2-3M12 9v4l3 2"),
    SEARCH("M19 10.5a8.5 8.5 0 1 1-17 0 8.5 8.5 0 1 1 17 0M16.5 16.5L22 22"),
    SLIDERS("M4 7h9m5 0h2M4 17h4m5 0h7M15 4v6M9 14v6");

    val path = PathParser().parsePathString(outline).toPath()
}

@Composable
internal fun OutlineIcon(
    icon: HubIcon,
    description: String? = null,
    color: Color = LocalContentColor.current,
    size: Dp = 24.dp
) {
    val semantics = if (description == null) Modifier else Modifier.semantics {
        contentDescription = description
    }
    Canvas(Modifier.size(size).then(semantics)) {
        scale(this.size.width / 24f, this.size.height / 24f, pivot = Offset.Zero) {
            when (icon) {
                HubIcon.PLAY, HubIcon.STAR_FILLED -> drawPath(icon.path, color)
                HubIcon.PAUSE, HubIcon.MORE_VERTICAL -> drawPath(icon.path, color, style = Stroke(3.8f, cap = StrokeCap.Round))
                else -> drawPath(icon.path, color, style = Stroke(1.8f, cap = StrokeCap.Round, join = StrokeJoin.Round))
            }
        }
    }
}

@Composable
internal fun HubHeader(
    title: String,
    onBack: (() -> Unit)? = null,
    leading: @Composable () -> Unit = {},
    action: @Composable () -> Unit = {}
) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (onBack != null) IconButton(onClick = onBack) { OutlineIcon(HubIcon.BACK, "Назад") }
        leading()
        Text(
            title,
            style = MaterialTheme.typography.titleLarge,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f).padding(start = if (onBack == null) 8.dp else 2.dp)
        )
        action()
    }
}

@Composable
internal fun HubCard(
    modifier: Modifier = Modifier,
    bordered: Boolean = false,
    borderColor: Color = MaterialTheme.colorScheme.outlineVariant,
    content: @Composable () -> Unit
) {
    Surface(
        modifier = modifier,
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surface,
        border = if (bordered) BorderStroke(1.dp, borderColor) else null,
        content = content
    )
}

/**
 * Small tonal controls sit inside a full-size touch target.
 */
@Composable
internal fun HubIconToggle(
    iconOn: HubIcon,
    iconOff: HubIcon,
    enabled: Boolean,
    descriptionOn: String,
    descriptionOff: String,
    onClick: () -> Unit
) {
    IconButton(
        onClick = onClick,
    ) {
        val colors = MaterialTheme.colorScheme
        Box(
            Modifier.size(38.dp).background(
                if (enabled) colors.primaryContainer else colors.surface,
                CircleShape
            ),
            contentAlignment = Alignment.Center
        ) {
            OutlineIcon(
                if (enabled) iconOn else iconOff,
                description = if (enabled) descriptionOn else descriptionOff,
                color = if (enabled) colors.onPrimaryContainer else colors.onSurfaceVariant,
                size = 22.dp
            )
        }
    }
}

@Composable
internal fun HubIconTile(
    icon: HubIcon,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.onPrimaryContainer
) {
    Box(
        modifier.size(48.dp).background(MaterialTheme.colorScheme.primaryContainer, MaterialTheme.shapes.medium),
        contentAlignment = Alignment.Center
    ) {
        OutlineIcon(icon, color = color, size = 27.dp)
    }
}

@Composable
internal fun HubDivider() {
    HorizontalDivider(
        modifier = Modifier.padding(horizontal = HubSpacing.card),
        thickness = 1.dp,
        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.48f)
    )
}

@Composable
internal fun HubPreferenceRow(
    icon: HubIcon,
    title: String,
    value: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    subtitle: String? = null
) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier.fillMaxWidth().heightIn(min = 52.dp)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = HubSpacing.card, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        OutlineIcon(icon, color = if (enabled) colors.onPrimaryContainer else colors.onSurfaceVariant)
        Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, color = if (enabled) colors.onSurface else colors.onSurfaceVariant)
            subtitle?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant) }
        }
        Text(
            value, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant,
            modifier = Modifier.weight(0.62f), textAlign = TextAlign.End, maxLines = 2, overflow = TextOverflow.Ellipsis
        )
        Spacer(Modifier.width(5.dp))
        OutlineIcon(HubIcon.CHEVRON, color = colors.onSurfaceVariant, size = 17.dp)
    }
}

@Composable
internal fun HubSwitch(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true
) {
    val colors = MaterialTheme.colorScheme
    Box(
        modifier.size(48.dp).toggleable(checked, enabled = enabled, role = Role.Switch, onValueChange = onCheckedChange),
        contentAlignment = Alignment.Center
    ) {
        Box(
            Modifier.size(width = 42.dp, height = 26.dp)
                .background(if (checked) HubColors.action else colors.surfaceVariant, CircleShape)
                .padding(3.dp)
        ) {
            Box(
                Modifier.align(if (checked) Alignment.CenterEnd else Alignment.CenterStart)
                    .size(20.dp)
                    .background(if (checked) Color(0xFFE8F2FF) else colors.onSurfaceVariant, CircleShape)
            )
        }
    }
}

@Composable
internal fun HubActionButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    color: Color = HubColors.action,
    shape: Shape = RoundedCornerShape(18.dp),
    leading: HubIcon? = null
) {
    Surface(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier,
        shape = shape,
        color = if (enabled) color else MaterialTheme.colorScheme.surfaceVariant,
        contentColor = if (enabled) Color.White else MaterialTheme.colorScheme.onSurfaceVariant
    ) {
        Row(
            Modifier.heightIn(min = 56.dp).padding(horizontal = 20.dp, vertical = 8.dp),
            horizontalArrangement = androidx.compose.foundation.layout.Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically
        ) {
            leading?.let { OutlineIcon(it, size = 22.dp); Spacer(Modifier.width(9.dp)) }
            Text(label, style = MaterialTheme.typography.labelLarge)
        }
    }
}
