package com.izakfoster.vitro.pkg.model

import kotlin.math.pow

enum class TonemapMode {
    ACES,
    FILMIC,
}

data class BloomSpec(
    val enabled: Boolean = true,
    val threshold: Float = 1.0f,
    val knee: Float = 0.5f,
    val intensity: Float = 0.5f,
    val radius: Float = 0.85f,
)

data class PostSpec(
    val exposure: Float = 1.0f,
    val tonemap: TonemapMode = TonemapMode.ACES,
    val bloom: BloomSpec = BloomSpec(),
)

enum class TextureColorSpace {
    SRGB,
    LINEAR,
}

enum class TextureFilter {
    LINEAR,
    NEAREST,
}

enum class TextureWrap {
    REPEAT,
    CLAMP,
    MIRROR,
}

data class TextureSpec(
    val uniform: String,
    val file: String,
    val colorSpace: TextureColorSpace,
    val filter: TextureFilter = TextureFilter.LINEAR,
    val wrap: TextureWrap = TextureWrap.CLAMP,
    val mipmaps: Boolean = true,
)

data class LoadedTexture(
    val spec: TextureSpec,
    val absolutePath: String,
)

/**
 * Resolved package parameter value ready for GL uniform upload.
 * Color values are stored in linear RGB (converted from sRGB hex per §2.2 / F4).
 */
sealed interface ParamValue {
    data class FloatValue(val value: Float) : ParamValue
    data class ColorValue(val r: Float, val g: Float, val b: Float) : ParamValue
    data class BoolValue(val value: Boolean) : ParamValue
    data class EnumValue(val index: Int) : ParamValue
}

object ColorMath {
    private val HEX_RGB_REGEX = Regex("^#[0-9A-Fa-f]{6}$")

    fun srgbChannelToLinear(channel: Float): Float {
        val c = channel.coerceIn(0f, 1f)
        return if (c <= 0.04045f) {
            c / 12.92f
        } else {
            ((c + 0.055f) / 1.055f).toDouble().pow(2.4).toFloat()
        }
    }

    fun srgbHexToLinear(hex: String): ParamValue.ColorValue {
        require(HEX_RGB_REGEX.matches(hex)) { "Invalid sRGB hex color: $hex" }
        val rgb = hex.substring(1).toInt(16)
        val r = ((rgb ushr 16) and 0xFF) / 255f
        val g = ((rgb ushr 8) and 0xFF) / 255f
        val b = (rgb and 0xFF) / 255f
        return ParamValue.ColorValue(
            r = srgbChannelToLinear(r),
            g = srgbChannelToLinear(g),
            b = srgbChannelToLinear(b),
        )
    }
}

/**
 * CPU-side description of a shader package sufficient to initialize or rebuild
 * all GPU resources on context loss.
 */
data class LoadedPackage(
    val id: String,
    val fragSource: String,
    val textures: List<LoadedTexture> = emptyList(),
    val post: PostSpec = PostSpec(),
)
