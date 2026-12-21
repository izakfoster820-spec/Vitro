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

object ObsidianTokens {
    val Canvas = Color(0xFF09090B)
    val Surface = Color(0xFF121216)
    val SurfaceElevated = Color(0xFF1A1A20)
    val GlassTint = Color(0xCC121216)
    val HairlineBorder = Color(0x1FFFFFFF)
    val TextPrimary = Color(0xFFF4F4F5)
    val TextSecondary = Color(0xFFA1A1AA)
    val Error = Color(0xFFEF4444)
    val OnError = Color(0xFF09090B)
}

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
    outline = ObsidianTokens.HairlineBorder,
    outlineVariant = ObsidianTokens.HairlineBorder,
    error = ObsidianTokens.Error,
    onError = ObsidianTokens.OnError,
)

private val ObsidianTypography = Typography(
    headlineSmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 22.sp,
        lineHeight = 28.sp,
        letterSpacing = (-0.3).sp,
    ),
    bodyMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 15.sp,
        lineHeight = 22.sp,
    ),
    labelLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 14.sp,
        lineHeight = 20.sp,
    ),
)

private val ObsidianShapes = Shapes(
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
