package com.izakfoster.vitro.pkg.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.math.pow

@Serializable
enum class TonemapMode {
    @SerialName("aces")
    ACES,

    @SerialName("filmic")
    FILMIC,
}

@Serializable
data class BloomSpec(
    val enabled: Boolean = true,
    val threshold: Float = 1.0f,
    val knee: Float = 0.5f,
    val intensity: Float = 0.5f,
    val radius: Float = 0.85f,
)

@Serializable
data class PostSpec(
    val exposure: Float = 1.0f,
    val tonemap: TonemapMode = TonemapMode.ACES,
    val bloom: BloomSpec = BloomSpec(),
)

@Serializable
enum class TextureColorSpace {
    @SerialName("srgb")
    SRGB,

    @SerialName("linear")
    LINEAR,
}

@Serializable
enum class TextureFilter {
    @SerialName("linear")
    LINEAR,

    @SerialName("nearest")
    NEAREST,
}

@Serializable
enum class TextureWrap {
    @SerialName("repeat")
    REPEAT,

    @SerialName("clamp")
    CLAMP,

    @SerialName("mirror")
    MIRROR,
}

@Serializable
data class TextureSpec(
    val uniform: String? = null,
    val file: String? = null,
    val slot: Int? = null,
    val path: String? = null,
    val colorSpace: TextureColorSpace = TextureColorSpace.SRGB,
    val filter: TextureFilter = TextureFilter.LINEAR,
    val wrap: TextureWrap = TextureWrap.CLAMP,
    val mipmaps: Boolean? = null,
) {
    val isSlotBased: Boolean get() = slot != null
    val resolvedUniform: String
        get() = slot?.let { "uTex$it" }
            ?: requireNotNull(uniform) { "TextureSpec requires either slot or uniform" }
    val resolvedSizeUniform: String?
        get() = slot?.let { "uTex${it}Size" }
    val resolvedPath: String
        get() = path ?: requireNotNull(file) { "TextureSpec requires either path or file" }
    val resolvedMipmaps: Boolean
        get() = mipmaps ?: !isSlotBased
}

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
