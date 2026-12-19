package app.marvis.gateway.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.marvis.gateway.data.ThemeMode

/** Marvis 品牌色：黑马 + 红围巾。 */
val Accent = Color(0xFFE23A2E)
val AccentDark = Color(0xFFFF6A5C)
val Ink = Color(0xFF111113)
val Paper = Color(0xFFFFFFFF)

private val LightColors = lightColorScheme(
    primary = Accent,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFFDECE9),
    onPrimaryContainer = Color(0xFF4A0F0A),
    secondaryContainer = Color(0xFFF3F3F5),
    background = Color(0xFFFCFCFD),
    onBackground = Ink,
    surface = Color.White,
    onSurface = Ink,
    surfaceVariant = Color(0xFFF4F4F6),
    onSurfaceVariant = Color(0xFF6B6B73),
    outline = Color(0xFFE3E3E7),
    error = Color(0xFFBA1A1A),
)

private val DarkColors = darkColorScheme(
    primary = AccentDark,
    onPrimary = Color(0xFF3A0A06),
    primaryContainer = Color(0xFF3A1512),
    onPrimaryContainer = Color(0xFFFFDAD5),
    secondaryContainer = Color(0xFF202024),
    background = Color(0xFF0B0B0C),
    onBackground = Color(0xFFF2F2F4),
    surface = Color(0xFF141416),
    onSurface = Color(0xFFF2F2F4),
    surfaceVariant = Color(0xFF1C1C20),
    onSurfaceVariant = Color(0xFFA8A8B0),
    outline = Color(0xFF2C2C31),
    error = Color(0xFFFFB4AB),
)

private val AppTypography = Typography(
    headlineSmall = TextStyle(fontSize = 24.sp, lineHeight = 32.sp, fontWeight = FontWeight.Bold),
    titleLarge = TextStyle(fontSize = 20.sp, lineHeight = 28.sp, fontWeight = FontWeight.SemiBold),
    titleMedium = TextStyle(fontSize = 16.sp, lineHeight = 24.sp, fontWeight = FontWeight.SemiBold),
    bodyLarge = TextStyle(fontSize = 16.sp, lineHeight = 26.sp),
    bodyMedium = TextStyle(fontSize = 14.sp, lineHeight = 22.sp),
    bodySmall = TextStyle(fontSize = 12.sp, lineHeight = 18.sp),
    labelLarge = TextStyle(fontSize = 14.sp, fontWeight = FontWeight.SemiBold),
    labelSmall = TextStyle(fontSize = 11.sp, lineHeight = 16.sp),
)

@Composable
fun MarvisTheme(themeMode: ThemeMode, content: @Composable () -> Unit) {
    val dark = when (themeMode) {
        ThemeMode.SYSTEM -> isSystemInDarkTheme()
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
    }
    MaterialTheme(
        colorScheme = if (dark) DarkColors else LightColors,
        typography = AppTypography,
        shapes = Shapes(
            small = RoundedCornerShape(12.dp),
            medium = RoundedCornerShape(18.dp),
            large = RoundedCornerShape(26.dp),
        ),
        content = content,
    )
}