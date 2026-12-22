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
 * Monochrome neutral chrome with 3-step tonal depth and semantic status accents; shaders supply all color.
 */
object ObsidianTokens {
    // 3-step monochrome tonal depth: Canvas -> Surface -> SurfaceElevated
    val Canvas = Color(0xFF09090B)
    val ControlTrack = Color(0xFF0D0E12)
    val Surface = Color(0xFF111216)
    val SurfaceElevated = Color(0xFF1C1D24)
    val SurfaceSelected = Color(0xFF22232A)

    val GlassTint = Color(0xE0111216)
    val GlassScrim = Color(0xCC09090B)

    val HairlineSubtle = Color(0x14FFFFFF) // 8% white
    val HairlineBorder = Color(0x14FFFFFF) // 8% white default container hairline
    val HairlineControl = Color(0x29FFFFFF) // 16% white resting interactive control border
    val HairlineBorderStrong = Color(0x38FFFFFF) // 22% white active/selected hairline border
    val SpecularHighlight = Color(0x24FFFFFF) // subtle top-edge 1 px inner specular highlight

    // Reserved strictly for the single primary CTA per screen (Import, Set as wallpaper, confirm).
    val PrimaryCta = Color(0xFFEAECEF)
    val OnPrimaryCta = Color(0xFF09090B)

    val SliderTrackActive = Color(0xFFD4D6DC)
    val SliderTrackInactive = Color(0x1FFFFFFF) // 12% white

    val TextPrimary = Color(0xFFF4F4F6)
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
    fontFeatureSettings = "tnum",
)

val ObsidianTabularLabelStyle = TextStyle(
    fontFamily = FontFamily.SansSerif,
    fontWeight = FontWeight.Medium,
    fontSize = 14.sp,
    lineHeight = 20.sp,
    fontFeatureSettings = "tnum",
)

private val ObsidianColorScheme = darkColorScheme(
    primary = ObsidianTokens.PrimaryCta,
    onPrimary = ObsidianTokens.OnPrimaryCta,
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
