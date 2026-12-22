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
