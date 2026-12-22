package com.izakfoster.vitro.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Dark Obsidian Glass design tokens (`DESIGN_SPEC.md`, blueprint §7).
 * Monochrome neutral chrome with a single semantic error accent; shaders supply all color.
 */
object ObsidianTokens {
    val Canvas = Color(0xFF09090B)
    val Surface = Color(0xFF121216)
    val SurfaceElevated = Color(0xFF1A1A20)
    val GlassTint = Color(0xCC121216)
    val GlassScrim = Color(0xB309090B)
    val HairlineBorder = Color(0x1FFFFFFF)
    val HairlineBorderStrong = Color(0x33FFFFFF)
    val TextPrimary = Color(0xFFF4F4F5)
    val TextSecondary = Color(0xFFA1A1AA)
    val TextMuted = Color(0xFF71717A)

    val Error = Color(0xFFEF4444)
    val ErrorText = Color(0xFFFCA5A5)
    val ErrorContainer = Color(0x26EF4444)
    val OnError = Color(0xFF09090B)

    val Warning = Color(0xFFF59E0B)
    val WarningText = Color(0xFFFCD34D)
    val WarningContainer = Color(0x24F59E0B)

    val Success = Color(0xFF22C55E)
    val SuccessText = Color(0xFF86EFAC)
}

val ObsidianMonoStyle = TextStyle(
    fontFamily = FontFamily.Monospace,
    fontWeight = FontWeight.Normal,
    fontSize = 12.sp,
    lineHeight = 18.sp,
)

private val ObsidianColorScheme = darkColorScheme(
    primary = ObsidianTokens.TextPrimary,
    onPrimary = ObsidianTokens.Canvas,
    secondary = ObsidianTokens.TextSecondary,
    onSecondary = ObsidianTokens.Canvas,
    background = ObsidianTokens.Canvas,
    onBackground = ObsidianTokens.TextPrimary,
    surface = ObsidianTokens.Surface,
    onSurface = ObsidianTokens.TextPrimary,
    surfaceVariant = ObsidianTokens.SurfaceElevated,
    onSurfaceVariant = ObsidianTokens.TextSecondary,
    surfaceContainerLowest = ObsidianTokens.Canvas,
    surfaceContainerLow = ObsidianTokens.Surface,
    surfaceContainer = ObsidianTokens.Surface,
    surfaceContainerHigh = ObsidianTokens.SurfaceElevated,
    surfaceContainerHighest = ObsidianTokens.SurfaceElevated,
    outline = ObsidianTokens.HairlineBorder,
    outlineVariant = ObsidianTokens.HairlineBorder,
    error = ObsidianTokens.Error,
    onError = ObsidianTokens.OnError,
    errorContainer = ObsidianTokens.ErrorContainer,
    onErrorContainer = ObsidianTokens.ErrorText,
)

private val ObsidianTypography = Typography(
    headlineMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 26.sp,
        lineHeight = 32.sp,
        letterSpacing = (-0.4).sp,
    ),
    headlineSmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 20.sp,
        lineHeight = 26.sp,
        letterSpacing = (-0.2).sp,
    ),
    titleMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 16.sp,
        lineHeight = 22.sp,
    ),
    titleSmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 14.sp,
        lineHeight = 20.sp,
    ),
    bodyMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 15.sp,
        lineHeight = 22.sp,
    ),
    bodySmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 13.sp,
        lineHeight = 18.sp,
    ),
    labelLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 14.sp,
        lineHeight = 20.sp,
    ),
    labelMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 12.sp,
        lineHeight = 16.sp,
    ),
)

val ObsidianShapes = Shapes(
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(14.dp),
    large = RoundedCornerShape(20.dp),
)

@Composable
fun ObsidianTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = ObsidianColorScheme,
        typography = ObsidianTypography,
        shapes = ObsidianShapes,
        content = content,
    )
}
