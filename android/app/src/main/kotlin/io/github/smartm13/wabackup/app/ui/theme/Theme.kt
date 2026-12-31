package io.github.smartm13.wabackup.app.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private val LightColors = lightColorScheme(
    primary = Color(0xFF005D59),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFB0EDE4),
    onPrimaryContainer = Color(0xFF003733),
    inversePrimary = Color(0xFF83D6CB),
    secondary = Color(0xFF435451),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFD3E6E2),
    onSecondaryContainer = Color(0xFF17211F),
    tertiary = Color(0xFF174F76),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFD9EDFF),
    onTertiaryContainer = Color(0xFF174F76),
    error = Color(0xFFA52A30),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFFDE4E3),
    onErrorContainer = Color(0xFF921F25),
    background = Color(0xFFF7FBFA),
    onBackground = Color(0xFF17211F),
    surface = Color(0xFFF7FBFA),
    onSurface = Color(0xFF17211F),
    surfaceVariant = Color(0xFFE3ECE9),
    onSurfaceVariant = Color(0xFF435451),
    surfaceTint = Color(0xFF005D59),
    outline = Color(0xFF70817D),
    outlineVariant = Color(0xFFC3D0CC),
    surfaceBright = Color(0xFFF7FBFA),
    surfaceDim = Color(0xFFD7DFDD),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFF0F6F4),
    surfaceContainer = Color(0xFFEAF2F0),
    surfaceContainerHigh = Color(0xFFE3ECE9),
    surfaceContainerHighest = Color(0xFFDCE6E3),
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFF83D6CB),
    onPrimary = Color(0xFF003733),
    primaryContainer = Color(0xFF084C47),
    onPrimaryContainer = Color(0xFFA9EEE3),
    inversePrimary = Color(0xFF005D59),
    secondary = Color(0xFFB9CBC7),
    onSecondary = Color(0xFF243330),
    secondaryContainer = Color(0xFF2F403D),
    onSecondaryContainer = Color(0xFFD5E7E3),
    tertiary = Color(0xFFA5D6FA),
    onTertiary = Color(0xFF0B2D45),
    tertiaryContainer = Color(0xFF153247),
    onTertiaryContainer = Color(0xFFA5D6FA),
    error = Color(0xFFFFB4AB),
    onError = Color(0xFF690005),
    errorContainer = Color(0xFF4C171A),
    onErrorContainer = Color(0xFFFFC2BE),
    background = Color(0xFF101615),
    onBackground = Color(0xFFE0EAE7),
    surface = Color(0xFF101615),
    onSurface = Color(0xFFE0EAE7),
    surfaceVariant = Color(0xFF27312E),
    onSurfaceVariant = Color(0xFFB9CBC7),
    surfaceTint = Color(0xFF83D6CB),
    outline = Color(0xFF8B9E99),
    outlineVariant = Color(0xFF3C4A47),
    surfaceBright = Color(0xFF353D3B),
    surfaceDim = Color(0xFF101615),
    surfaceContainerLowest = Color(0xFF0B100F),
    surfaceContainerLow = Color(0xFF171F1E),
    surfaceContainer = Color(0xFF1C2523),
    surfaceContainerHigh = Color(0xFF27312E),
    surfaceContainerHighest = Color(0xFF313C39),
)

@Immutable
data class ToneColors(val content: Color, val container: Color)

/** Status colors with a fixed meaning, always paired with an icon or a label. */
@Immutable
data class StatusColors(
    val verified: ToneColors,
    val active: ToneColors,
    val warning: ToneColors,
    val error: ToneColors,
)

private val LightStatus = StatusColors(
    verified = ToneColors(Color(0xFF165638), Color(0xFFDDF4E5)),
    active = ToneColors(Color(0xFF174F76), Color(0xFFD9EDFF)),
    warning = ToneColors(Color(0xFF674600), Color(0xFFFFF0CE)),
    error = ToneColors(Color(0xFF921F25), Color(0xFFFDE4E3)),
)

private val DarkStatus = StatusColors(
    verified = ToneColors(Color(0xFFABEAC2), Color(0xFF173A2A)),
    active = ToneColors(Color(0xFFA5D6FA), Color(0xFF153247)),
    warning = ToneColors(Color(0xFFF8D38B), Color(0xFF3D2B0D)),
    error = ToneColors(Color(0xFFFFC2BE), Color(0xFF4C171A)),
)

private val LocalStatusColors = staticCompositionLocalOf { LightStatus }

val MaterialTheme.statusColors: StatusColors
    @Composable
    @ReadOnlyComposable
    get() = LocalStatusColors.current

/** Sizes, speeds, ETAs, shard counts and hashes: digits keep their width while values change. */
val MetricTextStyle: TextStyle = TextStyle(
    fontFamily = FontFamily.Monospace,
    fontFeatureSettings = "tnum",
    fontWeight = FontWeight.Medium,
    fontSize = 14.sp,
    lineHeight = 20.sp,
)

private val AppTypography = Typography().run {
    copy(
        headlineSmall = headlineSmall.copy(fontWeight = FontWeight.SemiBold),
        titleMedium = titleMedium.copy(fontWeight = FontWeight.SemiBold),
    )
}

private val AppShapes = Shapes(
    small = RoundedCornerShape(8.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(24.dp),
)

/** The "quiet teal" scheme. Dynamic color is off so that status colors look the same on both phones. */
@Composable
fun WaBackupTheme(darkTheme: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalStatusColors provides if (darkTheme) DarkStatus else LightStatus) {
        MaterialTheme(
            colorScheme = if (darkTheme) DarkColors else LightColors,
            typography = AppTypography,
            shapes = AppShapes,
            content = content,
        )
    }
}
