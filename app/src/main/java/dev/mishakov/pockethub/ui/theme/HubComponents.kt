package dev.mishakov.pockethub.ui.theme

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

internal enum class HubIcon(outline: String) {
    BACK("M19 12H5m7-7-7 7 7 7"),
    CHEVRON("M9 6l6 6-6 6"),
    SETTINGS("M10 3h4l.7 2.7 2 .9 2.5-.8 2 3.4-2 1.9v1.8l2 1.9-2 3.4-2.5-.8-2 .9L14 21h-4l-.7-2.7-2-.9-2.5.8-2-3.4 2-1.9v-1.8l-2-1.9 2-3.4 2.5.8 2-.9ZM15 12a3 3 0 1 1-6 0 3 3 0 1 1 6 0"),
    BELL("M18 8a6 6 0 0 0-12 0c0 7-3 7-3 9h18c0-2-3-2-3-9M10 21h4"),
    TIMER("M21 13a9 9 0 1 1-18 0 9 9 0 1 1 18 0M9 1h6m3 4 2-2m-8 6v4l3 2"),
    HOURGLASS("M7 3h10M7 21h10M8 3v4l4 4 4-4V3M8 21v-4l4-4 4 4v4"),
    DUMBBELL("M6.5 7v10M4 9v6m13.5-8v10M20 9v6M8.5 7v10m7-10v10M8.5 12h7"),
    COFFEE("M5 9h11v3.5A4.5 4.5 0 0 1 11.5 17H9.5A4.5 4.5 0 0 1 5 12.5V9Zm11 .8h1.8a2.2 2.2 0 0 1 0 4.4H16M4 21h13"),
    REPEAT("M17 3l3 3-3 3M20 6H8a4 4 0 0 0-4 4v1M7 21l-3-3 3-3M4 18h12a4 4 0 0 0 4-4v-1"),
    CHECK("M21 12a9 9 0 1 1-18 0 9 9 0 1 1 18 0M8 12l3 3 5-6"),
    BRIEFCASE("M3 8h18v11H3zM9 8V5h6v3M3 12h18"),
    LIST("M8 6h13M8 12h13M8 18h13M3.5 6h.01M3.5 12h.01M3.5 18h.01"),
    BOOKMARK("M6 3h12v18l-6-4-6 4Z"),
    PAUSE("M9 5v14m6-14v14"),
    PLAY("M8 5l12 7-12 7Z"),
    RESET("M3 11a9 9 0 1 1 2 7M3 5v6h6"),
    EDIT("M4 16l12-12 4 4L8 20H4Zm10-10 4 4"),
    DELETE("M4 7h16M9 7V4h6v3M6 7l1 13h10l1-13M10 10v7m4-7v7"),
    ADD("M12 5v14M5 12h14"),
    INFO("M21 12a9 9 0 1 1-18 0 9 9 0 1 1 18 0M12 11v5m0-8v.1"),
    VOLUME("M4 9v6h4l5 4V5L8 9H4M16 8.5a5 5 0 0 1 0 7M18.5 6a8 8 0 0 1 0 12"),
    VOLUME_OFF("M4 9v6h4l5 4V5L8 9H4M16.5 9.5l5 5m0-5-5 5"),
    VIBRATE("M9 5a1 1 0 0 1 1-1h4a1 1 0 0 1 1 1v14a1 1 0 0 1-1 1h-4a1 1 0 0 1-1-1zM5.5 8v8m13-8v8"),
    VIBRATE_OFF("M9 5a1 1 0 0 1 1-1h4a1 1 0 0 1 1 1v14a1 1 0 0 1-1 1h-4a1 1 0 0 1-1-1zM5.5 8v2.5m0 3V16m13-8v2.5m0 3V16M4 4l16 16"),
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
            drawPath(icon.path, color, style = Stroke(1.7f, cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
    }
}

@Composable
internal fun HubHeader(title: String, onBack: (() -> Unit)? = null, action: @Composable () -> Unit = {}) {
    Row(Modifier.fillMaxWidth().padding(horizontal = HubSpacing.gap), verticalAlignment = Alignment.CenterVertically) {
        if (onBack != null) IconButton(onClick = onBack) { OutlineIcon(HubIcon.BACK, "Назад") }
        Text(
            title,
            style = MaterialTheme.typography.titleLarge,
            maxLines = 1,
            modifier = Modifier.weight(1f).padding(start = if (onBack == null) HubSpacing.gap else 0.dp)
        )
        action()
    }
}

@Composable
internal fun HubCard(
    modifier: Modifier = Modifier,
    bordered: Boolean = false,
    content: @Composable () -> Unit
) {
    Surface(
        modifier = modifier,
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surface,
        border = if (bordered) BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant) else null,
        content = content
    )
}

/**
 * Header icon toggle with a clearly readable on/off state: a filled tonal circle
 * when enabled and a plain outline when disabled.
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
        modifier = if (enabled) {
            Modifier.background(MaterialTheme.colorScheme.primaryContainer, CircleShape)
        } else {
            Modifier
        }
    ) {
        OutlineIcon(
            if (enabled) iconOn else iconOff,
            description = if (enabled) descriptionOn else descriptionOff,
            color = if (enabled) {
                MaterialTheme.colorScheme.onPrimaryContainer
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            }
        )
    }
}
