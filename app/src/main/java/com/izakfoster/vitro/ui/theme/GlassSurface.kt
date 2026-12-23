package com.izakfoster.vitro.ui.theme

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.ImageShader
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import kotlin.random.Random

/**
 * Lazily generated 64x64 deterministic monochrome grain tile for Dark Obsidian Glass surfaces.
 * Avoids backdrop blur, Haze, gradients, and per-frame allocations.
 */
private object GrainTexture {
    private const val SIZE = 64

    val bitmap: ImageBitmap by lazy {
        val rng = Random(0x56495452) // deterministic seed ("VITR")
        val pixels = IntArray(SIZE * SIZE)
        for (i in pixels.indices) {
            val luma = rng.nextInt(256)
            pixels[i] = (0xFF shl 24) or (luma shl 16) or (luma shl 8) or luma
        }
        Bitmap.createBitmap(pixels, SIZE, SIZE, Bitmap.Config.ARGB_8888).asImageBitmap()
    }
}

/**
 * Translucent obsidian surface with subtle static grain, optional 1 px top-edge inner specular
 * highlight, and a 1 dp hairline border.
 */
fun Modifier.obsidianGlass(
    shape: Shape = RoundedCornerShape(14.dp),
    containerColor: Color = ObsidianTokens.GlassTint,
    borderColor: Color = ObsidianTokens.HairlineBorder,
    grainAlpha: Float = 0.028f,
    specularHighlight: Boolean = false,
): Modifier = this
    .clip(shape)
    .background(containerColor, shape)
    .drawWithCache {
        val brush = ShaderBrush(
            ImageShader(
                image = GrainTexture.bitmap,
                tileModeX = TileMode.Repeated,
                tileModeY = TileMode.Repeated,
            ),
        )
        val insetPx = 8.dp.toPx().coerceAtMost(size.width * 0.25f)
        val highlightY = 1.dp.toPx() + 0.5f
        onDrawBehind {
            if (grainAlpha > 0f) {
                drawRect(brush = brush, alpha = grainAlpha)
            }
            if (specularHighlight && size.width > insetPx * 2f) {
                drawLine(
                    color = ObsidianTokens.SpecularHighlight,
                    start = Offset(insetPx, highlightY),
                    end = Offset(size.width - insetPx, highlightY),
                    strokeWidth = 1f,
                )
            }
        }
    }
    .border(width = 1.dp, color = borderColor, shape = shape)

/**
 * Translucent obsidian glass chrome whose background fill, grain, top specular highlight, and
 * 1 dp hairline border modulate smoothly by [chromeAlpha] during draw without altering child
 * content opacity (used by Studio's floating dock when auto-ghosting during slider drags).
 */
fun Modifier.obsidianGlassChrome(
    shape: Shape = RoundedCornerShape(24.dp),
    containerColor: Color = Color(0x940B0D12),
    borderColor: Color = Color.White.copy(alpha = 0.14f),
    grainAlpha: Float = 0.02f,
    specularHighlight: Boolean = true,
    chromeAlpha: () -> Float = { 1f },
): Modifier = this
    .clip(shape)
    .drawWithCache {
        val brush = ShaderBrush(
            ImageShader(
                image = GrainTexture.bitmap,
                tileModeX = TileMode.Repeated,
                tileModeY = TileMode.Repeated,
            ),
        )
        val borderWidthPx = 1.dp.toPx()
        val insetPx = 16.dp.toPx().coerceAtMost(size.width * 0.25f)
        val highlightY = borderWidthPx + 0.5f
        val outline = shape.createOutline(size, layoutDirection, this)
        onDrawBehind {
            val scale = chromeAlpha().coerceIn(0f, 1f)
            if (scale <= 0.001f) return@onDrawBehind
            drawOutline(
                outline = outline,
                color = containerColor.copy(alpha = containerColor.alpha * scale),
            )
            if (grainAlpha > 0f) {
                drawRect(brush = brush, alpha = grainAlpha * scale)
            }
            if (specularHighlight && size.width > insetPx * 2f) {
                drawLine(
                    color = ObsidianTokens.SpecularHighlight.copy(
                        alpha = ObsidianTokens.SpecularHighlight.alpha * scale,
                    ),
                    start = Offset(insetPx, highlightY),
                    end = Offset(size.width - insetPx, highlightY),
                    strokeWidth = 1f,
                )
            }
            drawOutline(
                outline = outline,
                color = borderColor.copy(alpha = borderColor.alpha * scale),
                style = Stroke(width = borderWidthPx),
            )
        }
    }

/**
 * Elevated smoky obsidian glass active pill replacing harsh solid white fills on segmented
 * controls, preset chips, and active HUD indicators.
 */
fun Modifier.obsidianPill(
    selected: Boolean,
    shape: Shape = RoundedCornerShape(8.dp),
    restingColor: Color = Color.Transparent,
    restingBorderColor: Color = Color.Transparent,
): Modifier = if (selected) {
    this.obsidianGlass(
        shape = shape,
        containerColor = ObsidianTokens.SurfaceSelected,
        borderColor = ObsidianTokens.HairlineBorderStrong,
        grainAlpha = 0.024f,
        specularHighlight = true,
    )
} else {
    this
        .clip(shape)
        .then(
            if (restingColor != Color.Transparent) {
                Modifier.background(restingColor, shape)
            } else {
                Modifier
            },
        )
        .then(
            if (restingBorderColor != Color.Transparent) {
                Modifier.border(width = 1.dp, color = restingBorderColor, shape = shape)
            } else {
                Modifier
            },
        )
}
