package dev.mishakov.pockethub.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

// Dark palette: AppShelf 2.34.0, FluentUi.cs. Light roles are adapted for Android.
private val darkPalette = darkColorScheme(
    primary = Color(0xFF88B8FF), onPrimary = Color(0xFF102848),
    primaryContainer = Color(0xFF263C5C), onPrimaryContainer = Color(0xFFD8E7FF),
    secondary = Color(0xFF59D9B4), onSecondary = Color(0xFF0A362D),
    tertiary = Color(0xFFFFC77B), onTertiary = Color(0xFF432900),
    error = Color(0xFFFFB4AB), onError = Color(0xFF690005),
    errorContainer = Color(0xFF842D37), onErrorContainer = Color(0xFFFFE9E9),
    background = Color(0xFF0E1420), onBackground = Color(0xFFF4F7FD),
    surface = Color(0xFF192334), onSurface = Color(0xFFF4F7FD),
    surfaceContainer = Color(0xFF222E43), surfaceContainerHigh = Color(0xFF293750),
    surfaceVariant = Color(0xFF30415C), onSurfaceVariant = Color(0xFFAABAD0),
    outline = Color(0xFF8193AB), outlineVariant = Color(0xFF34445B)
)

private val lightPalette = lightColorScheme(
    primary = Color(0xFF2458A0), onPrimary = Color.White,
    primaryContainer = Color(0xFFDEEAFF), onPrimaryContainer = Color(0xFF143C75),
    secondary = Color(0xFF116B55), onSecondary = Color.White,
    tertiary = Color(0xFF8A5208), onTertiary = Color.White,
    error = Color(0xFFB32737), onError = Color.White,
    errorContainer = Color(0xFFFFE1E3), onErrorContainer = Color(0xFF8B1625),
    background = Color(0xFFF1F5FC), onBackground = Color(0xFF192334),
    surface = Color(0xFFFCFDFF), onSurface = Color(0xFF192334),
    surfaceContainer = Color(0xFFEAF0FA), surfaceContainerHigh = Color(0xFFE2EAF7),
    surfaceVariant = Color(0xFFE1EAF8), onSurfaceVariant = Color(0xFF475872),
    outline = Color(0xFF64758D), outlineVariant = Color(0xFFCCD8E9)
)

internal object HubSpacing {
    val page = 16.dp
    val card = 12.dp
    val gap = 8.dp
}

internal val LocalCycleRestColor = staticCompositionLocalOf { Color(0xFF6C4593) }

@Composable
fun PocketHubTheme(dark: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalCycleRestColor provides if (dark) Color(0xFFD9ABFF) else Color(0xFF6C4593)) {
        MaterialTheme(
            colorScheme = if (dark) darkPalette else lightPalette,
            shapes = Shapes(
                small = RoundedCornerShape(8.dp),
                medium = RoundedCornerShape(12.dp),
                large = RoundedCornerShape(16.dp)
            ),
            content = content
        )
    }
}
