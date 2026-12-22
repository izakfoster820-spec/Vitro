package com.izakfoster.vitro.ui.theme

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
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
 * Translucent obsidian surface with subtle static grain and a 1 dp hairline border.
 */
fun Modifier.obsidianGlass(
    shape: Shape = RoundedCornerShape(14.dp),
    containerColor: Color = ObsidianTokens.GlassTint,
    borderColor: Color = ObsidianTokens.HairlineBorder,
    grainAlpha: Float = 0.032f,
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
        onDrawBehind {
            if (grainAlpha > 0f) {
                drawRect(brush = brush, alpha = grainAlpha)
            }
        }
    }
    .border(width = 1.dp, color = borderColor, shape = shape)
