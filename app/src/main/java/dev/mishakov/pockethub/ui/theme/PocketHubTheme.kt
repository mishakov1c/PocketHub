package dev.mishakov.pockethub.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private val darkPalette = darkColorScheme(
    primary = Color(0xFF398BFA), onPrimary = Color(0xFF09172B),
    primaryContainer = Color(0xFF1C3150), onPrimaryContainer = Color(0xFF93BEFF),
    secondary = Color(0xFFB894FF), onSecondary = Color(0xFF21123D),
    tertiary = Color(0xFF7DDAE4), onTertiary = Color(0xFF14353A),
    error = Color(0xFFFF7580), onError = Color(0xFF49020D),
    errorContainer = Color(0xFF63202B), onErrorContainer = Color(0xFFFFE9E9),
    background = Color(0xFF0D131E), onBackground = Color(0xFFF1F5FF),
    surface = Color(0xFF172234), onSurface = Color(0xFFF1F5FF),
    surfaceContainer = Color(0xFF1B283D), surfaceContainerHigh = Color(0xFF22324A),
    surfaceVariant = Color(0xFF30415E), onSurfaceVariant = Color(0xFFA6B7D1),
    outline = Color(0xFF869AB8), outlineVariant = Color(0xFF29374D)
)

private val lightPalette = lightColorScheme(
    primary = Color(0xFF185FBD), onPrimary = Color.White,
    primaryContainer = Color(0xFFDEEAFF), onPrimaryContainer = Color(0xFF143C75),
    secondary = Color(0xFF6940B7), onSecondary = Color.White,
    tertiary = Color(0xFF0B697D), onTertiary = Color.White,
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
    val card = 14.dp
    val gap = 10.dp
}

internal object HubColors {
    val action = Color(0xFF276FDD)
    val destructiveAction = Color(0xFFEB3F52)
    val tomato = Color(0xFFFF505D)
    val purple = Color(0xFF9860F5)
    val blue = Color(0xFF398BFA)
}

internal val LocalHubDark = staticCompositionLocalOf { false }

private val hubTypography = Typography().run {
    copy(
        titleLarge = titleLarge.copy(fontSize = 23.sp, lineHeight = 28.sp, fontWeight = FontWeight.SemiBold),
        titleMedium = titleMedium.copy(fontWeight = FontWeight.SemiBold, letterSpacing = 0.sp),
        titleSmall = titleSmall.copy(fontWeight = FontWeight.SemiBold, letterSpacing = 0.sp),
        bodyLarge = bodyLarge.copy(fontSize = 15.sp, lineHeight = 21.sp, letterSpacing = 0.sp),
        bodyMedium = bodyMedium.copy(letterSpacing = 0.sp),
        bodySmall = bodySmall.copy(fontSize = 13.sp, lineHeight = 17.sp, letterSpacing = 0.sp),
        labelLarge = labelLarge.copy(fontWeight = FontWeight.SemiBold, letterSpacing = 0.sp)
    )
}

@Composable
fun PocketHubTheme(dark: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalHubDark provides dark) {
        MaterialTheme(
            colorScheme = if (dark) darkPalette else lightPalette,
            typography = hubTypography,
            shapes = Shapes(
                small = RoundedCornerShape(8.dp),
                medium = RoundedCornerShape(16.dp),
                large = RoundedCornerShape(20.dp)
            ),
            content = content
        )
    }
}
