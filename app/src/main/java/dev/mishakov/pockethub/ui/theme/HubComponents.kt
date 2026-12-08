package dev.mishakov.pockethub.ui.theme

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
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
import androidx.compose.ui.unit.dp

internal enum class HubIcon(outline: String) {
    BACK("M19 12H5m7-7-7 7 7 7"),
    SETTINGS("M10 3h4l.7 2.7 2 .9 2.5-.8 2 3.4-2 1.9v1.8l2 1.9-2 3.4-2.5-.8-2 .9L14 21h-4l-.7-2.7-2-.9-2.5.8-2-3.4 2-1.9v-1.8l-2-1.9 2-3.4 2.5.8 2-.9ZM15 12a3 3 0 1 1-6 0 3 3 0 1 1 6 0"),
    BELL("M18 8a6 6 0 0 0-12 0c0 7-3 7-3 9h18c0-2-3-2-3-9M10 21h4"),
    TIMER("M21 13a9 9 0 1 1-18 0 9 9 0 1 1 18 0M9 1h6m3 4 2-2m-8 6v4l3 2"),
    PAUSE("M9 5v14m6-14v14"),
    PLAY("M8 5l12 7-12 7Z"),
    RESET("M3 11a9 9 0 1 1 2 7M3 5v6h6"),
    EDIT("M4 16l12-12 4 4L8 20H4Zm10-10 4 4"),
    DELETE("M4 7h16M9 7V4h6v3M6 7l1 13h10l1-13M10 10v7m4-7v7"),
    ADD("M12 5v14M5 12h14"),
    INFO("M21 12a9 9 0 1 1-18 0 9 9 0 1 1 18 0M12 11v5m0-8v.1");

    val path = PathParser().parsePathString(outline).toPath()
}

@Composable
internal fun OutlineIcon(
    icon: HubIcon,
    description: String? = null,
    color: Color = LocalContentColor.current
) {
    val semantics = if (description == null) Modifier else Modifier.semantics {
        contentDescription = description
    }
    Canvas(Modifier.size(24.dp).then(semantics)) {
        scale(size.width / 24f, size.height / 24f, pivot = Offset.Zero) {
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
            modifier = Modifier.weight(1f).padding(start = if (onBack == null) HubSpacing.gap else 0.dp)
        )
        action()
    }
}

@Composable
internal fun HubCard(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Surface(
        modifier = modifier,
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        content = content
    )
}
