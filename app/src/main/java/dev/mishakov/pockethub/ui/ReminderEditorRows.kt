package dev.mishakov.pockethub.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.mishakov.pockethub.ui.theme.HubIcon
import dev.mishakov.pockethub.ui.theme.HubSpacing
import dev.mishakov.pockethub.ui.theme.OutlineIcon

@Composable
internal fun EditorRow(
    icon: HubIcon?, label: String, value: String, enabled: Boolean,
    modifier: Modifier = Modifier, click: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier.fillMaxWidth().heightIn(min = 52.dp)
            .clickable(enabled = enabled, role = Role.Button, onClick = click)
            .padding(horizontal = HubSpacing.card, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        if (icon != null) OutlineIcon(icon, color = colors.primary)
        BoxWithConstraints(Modifier.weight(1f)) {
            if (value.length > 18 || maxWidth < 214.dp * LocalDensity.current.fontScale) {
                Column {
                    Text(label, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                    Text(value, color = colors.primary)
                }
            } else {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(label)
                    Text(value, color = colors.primary)
                }
            }
        }
        OutlineIcon(HubIcon.CHEVRON, color = colors.onSurfaceVariant, size = 17.dp)
    }
}

@Composable
internal fun QuietBoundary(label: String, hour: Int, enabled: Boolean, modifier: Modifier, click: () -> Unit) {
    Row(
        modifier.heightIn(min = 56.dp).clickable(enabled = enabled, role = Role.Button, onClick = click)
            .padding(horizontal = HubSpacing.card, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(quietHourLabel(hour), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
        }
        OutlineIcon(HubIcon.CHEVRON, size = 17.dp)
    }
}

@Composable
internal fun EditorError(message: String) {
    Text(
        message, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium,
        modifier = Modifier.padding(horizontal = HubSpacing.card, vertical = 4.dp)
            .semantics { liveRegion = LiveRegionMode.Polite }
    )
}
