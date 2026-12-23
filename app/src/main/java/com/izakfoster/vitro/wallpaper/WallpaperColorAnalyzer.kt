package com.izakfoster.vitro.wallpaper

import android.app.WallpaperColors
import android.graphics.Color
import android.os.Build
import kotlin.math.pow

/**
 * Analyzed palette and contrast metadata derived from a downsampled frame (GL bottom-to-top rows).
 */
data class WallpaperColorAnalysis(
    val primaryArgb: Int,
    val secondaryArgb: Int,
    val tertiaryArgb: Int,
    val topStripLuminance: Float,
    val overallLuminance: Float,
    val supportsDarkText: Boolean,
    val supportsDarkTheme: Boolean,
)

/**
 * Pure-Kotlin color and contrast analyzer for downsampled `RGBA8` GL frames.
 *
 * All pixel math ([analyze], [isMeaningfullyDifferent], [relativeLuminance]) has zero Android
 * runtime dependencies so it can be unit-tested directly on the JVM. Only [defaultWallpaperColors]
 * and [toWallpaperColors] construct Android [WallpaperColors].
 */
object WallpaperColorAnalyzer {

    const val DEFAULT_DARK_ARGB: Int = 0xFF0A0C12.toInt()
    private const val FALLBACK_LIGHT_ARGB: Int = 0xFFF2F4F8.toInt()

    const val TOP_STRIP_FRACTION: Float = 0.16f
    const val DARK_TEXT_LUMINANCE_THRESHOLD: Float = 0.62f
    const val DARK_THEME_LUMINANCE_THRESHOLD: Float = 0.45f

    private const val HISTOGRAM_BUCKETS: Int = 16 * 16 * 16
    private const val MIN_PALETTE_DISTANCE_SQ: Int = 40 * 40
    private const val MEANINGFUL_COLOR_DELTA_SQ: Int = 20 * 20

    val DEFAULT_ANALYSIS: WallpaperColorAnalysis = WallpaperColorAnalysis(
        primaryArgb = DEFAULT_DARK_ARGB,
        secondaryArgb = DEFAULT_DARK_ARGB,
        tertiaryArgb = DEFAULT_DARK_ARGB,
        topStripLuminance = 0f,
        overallLuminance = 0f,
        supportsDarkText = false,
        supportsDarkTheme = true,
    )

    /**
     * Analyzes an `RGBA8` pixel buffer in OpenGL `glReadPixels` row order:
     * row `0` is the BOTTOM of the screen and row `height - 1` is the TOP (status bar).
     */
    fun analyze(rgba: ByteArray, width: Int, height: Int): WallpaperColorAnalysis {
        if (width <= 0 || height <= 0) return DEFAULT_ANALYSIS
        val pixelCount = width.toLong() * height.toLong()
        if (pixelCount <= 0L || rgba.size.toLong() < pixelCount * 4L) {
            return DEFAULT_ANALYSIS
        }

        val topStripRowCount = (height * TOP_STRIP_FRACTION).toInt().coerceAtLeast(1)
        val topStripStartRow = (height - topStripRowCount).coerceIn(0, height - 1)

        val counts = IntArray(HISTOGRAM_BUCKETS)
        val rSum = LongArray(HISTOGRAM_BUCKETS)
        val gSum = LongArray(HISTOGRAM_BUCKETS)
        val bSum = LongArray(HISTOGRAM_BUCKETS)

        var overallLumSum = 0.0
        var topLumSum = 0.0
        var topCount = 0

        for (y in 0 until height) {
            val isTopStrip = y >= topStripStartRow
            val rowOffset = y * width * 4
            for (x in 0 until width) {
                val idx = rowOffset + x * 4
                val r = rgba[idx].toInt() and 0xFF
                val g = rgba[idx + 1].toInt() and 0xFF
                val b = rgba[idx + 2].toInt() and 0xFF

                val lum = relativeLuminanceRgb(r, g, b)
                overallLumSum += lum
                if (isTopStrip) {
                    topLumSum += lum
                    topCount++
                }

                val bucket = ((r ushr 4) shl 8) or ((g ushr 4) shl 4) or (b ushr 4)
                counts[bucket]++
                rSum[bucket] += r.toLong()
                gSum[bucket] += g.toLong()
                bSum[bucket] += b.toLong()
            }
        }

        val overallLuminance = (overallLumSum / pixelCount.toDouble()).toFloat()
        val topStripLuminance = (topLumSum / topCount.coerceAtLeast(1).toDouble()).toFloat()
        val supportsDarkText = topStripLuminance >= DARK_TEXT_LUMINANCE_THRESHOLD
        val supportsDarkTheme = overallLuminance < DARK_THEME_LUMINANCE_THRESHOLD

        val buckets = ArrayList<ColorBucket>()
        for (i in 0 until HISTOGRAM_BUCKETS) {
            val c = counts[i]
            if (c > 0) {
                val mr = (rSum[i] / c).toInt().coerceIn(0, 255)
                val mg = (gSum[i] / c).toInt().coerceIn(0, 255)
                val mb = (bSum[i] / c).toInt().coerceIn(0, 255)
                val argb = (0xFF shl 24) or (mr shl 16) or (mg shl 8) or mb
                buckets.add(ColorBucket(count = c, argb = argb))
            }
        }
        buckets.sortByDescending { it.count }

        val primaryArgb = buckets.firstOrNull()?.argb ?: DEFAULT_DARK_ARGB

        val secondaryArgb = buckets.drop(1).firstOrNull {
            rgbDistanceSq(it.argb, primaryArgb) >= MIN_PALETTE_DISTANCE_SQ
        }?.argb ?: buckets.getOrNull(1)?.argb ?: primaryArgb

        val tertiaryArgb = buckets.drop(1).firstOrNull {
            it.argb != secondaryArgb &&
                rgbDistanceSq(it.argb, primaryArgb) >= MIN_PALETTE_DISTANCE_SQ &&
                rgbDistanceSq(it.argb, secondaryArgb) >= MIN_PALETTE_DISTANCE_SQ
        }?.argb ?: buckets.drop(1).firstOrNull {
            it.argb != secondaryArgb
        }?.argb ?: secondaryArgb

        return WallpaperColorAnalysis(
            primaryArgb = primaryArgb,
            secondaryArgb = secondaryArgb,
            tertiaryArgb = tertiaryArgb,
            topStripLuminance = topStripLuminance,
            overallLuminance = overallLuminance,
            supportsDarkText = supportsDarkText,
            supportsDarkTheme = supportsDarkTheme,
        )
    }

    fun isMeaningfullyDifferent(
        previous: WallpaperColorAnalysis?,
        current: WallpaperColorAnalysis,
    ): Boolean {
        if (previous == null) return true
        if (previous.supportsDarkText != current.supportsDarkText ||
            previous.supportsDarkTheme != current.supportsDarkTheme
        ) {
            return true
        }
        return rgbDistanceSq(previous.primaryArgb, current.primaryArgb) >= MEANINGFUL_COLOR_DELTA_SQ ||
            rgbDistanceSq(previous.secondaryArgb, current.secondaryArgb) >= MEANINGFUL_COLOR_DELTA_SQ ||
            rgbDistanceSq(previous.tertiaryArgb, current.tertiaryArgb) >= MEANINGFUL_COLOR_DELTA_SQ
    }

    fun defaultWallpaperColors(): WallpaperColors = toWallpaperColors(DEFAULT_ANALYSIS)

    fun toWallpaperColors(analysis: WallpaperColorAnalysis): WallpaperColors {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            var hints = 0
            if (analysis.supportsDarkText) {
                hints = hints or WallpaperColors.HINT_SUPPORTS_DARK_TEXT
            }
            if (analysis.supportsDarkTheme) {
                hints = hints or WallpaperColors.HINT_SUPPORTS_DARK_THEME
            }
            return WallpaperColors(
                Color.valueOf(analysis.primaryArgb),
                Color.valueOf(analysis.secondaryArgb),
                Color.valueOf(analysis.tertiaryArgb),
                hints,
            )
        }

        val primaryLum = relativeLuminance(analysis.primaryArgb)
        val primary: Int
        val secondary: Int
        if (!analysis.supportsDarkText && primaryLum >= DARK_TEXT_LUMINANCE_THRESHOLD) {
            primary = DEFAULT_DARK_ARGB
            secondary = analysis.primaryArgb
        } else if (analysis.supportsDarkText && primaryLum < DARK_TEXT_LUMINANCE_THRESHOLD) {
            primary = FALLBACK_LIGHT_ARGB
            secondary = analysis.primaryArgb
        } else {
            primary = analysis.primaryArgb
            secondary = analysis.secondaryArgb
        }
        return WallpaperColors(
            Color.valueOf(primary),
            Color.valueOf(secondary),
            Color.valueOf(analysis.tertiaryArgb),
        )
    }

    fun relativeLuminance(argb: Int): Float {
        val r = (argb ushr 16) and 0xFF
        val g = (argb ushr 8) and 0xFF
        val b = argb and 0xFF
        return relativeLuminanceRgb(r, g, b)
    }

    private fun relativeLuminanceRgb(r: Int, g: Int, b: Int): Float {
        return 0.2126f * srgbToLinear(r / 255f) +
            0.7152f * srgbToLinear(g / 255f) +
            0.0722f * srgbToLinear(b / 255f)
    }

    private fun srgbToLinear(c: Float): Float {
        return if (c <= 0.04045f) {
            c / 12.92f
        } else {
            ((c + 0.055f) / 1.055f).toDouble().pow(2.4).toFloat()
        }
    }

    private fun rgbDistanceSq(a: Int, b: Int): Int {
        val dr = ((a ushr 16) and 0xFF) - ((b ushr 16) and 0xFF)
        val dg = ((a ushr 8) and 0xFF) - ((b ushr 8) and 0xFF)
        val db = (a and 0xFF) - (b and 0xFF)
        return dr * dr + dg * dg + db * db
    }

    private class ColorBucket(
        val count: Int,
        val argb: Int,
    )
}
