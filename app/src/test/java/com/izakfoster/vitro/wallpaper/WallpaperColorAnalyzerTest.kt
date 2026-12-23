package com.izakfoster.vitro.wallpaper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WallpaperColorAnalyzerTest {

    private fun buildFrame(
        width: Int = 32,
        height: Int = 32,
        pixelColor: (x: Int, y: Int) -> Int,
    ): ByteArray {
        val rgba = ByteArray(width * height * 4)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val argb = pixelColor(x, y)
                val idx = (y * width + x) * 4
                rgba[idx] = ((argb ushr 16) and 0xFF).toByte()
                rgba[idx + 1] = ((argb ushr 8) and 0xFF).toByte()
                rgba[idx + 2] = (argb and 0xFF).toByte()
                rgba[idx + 3] = 0xFF.toByte()
            }
        }
        return rgba
    }

    @Test
    fun darkSpaceFrameDoesNotSupportDarkTextAndSupportsDarkTheme() {
        val frame = buildFrame { _, _ -> 0xFF0A0C12.toInt() }
        val analysis = WallpaperColorAnalyzer.analyze(frame, 32, 32)

        assertFalse(analysis.supportsDarkText)
        assertTrue(analysis.supportsDarkTheme)
        assertTrue(analysis.topStripLuminance < WallpaperColorAnalyzer.DARK_TEXT_LUMINANCE_THRESHOLD)
        assertTrue(analysis.overallLuminance < WallpaperColorAnalyzer.DARK_THEME_LUMINANCE_THRESHOLD)
        assertEquals(0xFF0A0C12.toInt(), analysis.primaryArgb)
    }

    @Test
    fun brightDaylightFrameSupportsDarkTextAndNotDarkTheme() {
        val frame = buildFrame { _, _ -> 0xFFF5F7FA.toInt() }
        val analysis = WallpaperColorAnalyzer.analyze(frame, 32, 32)

        assertTrue(analysis.supportsDarkText)
        assertFalse(analysis.supportsDarkTheme)
        assertTrue(analysis.topStripLuminance >= WallpaperColorAnalyzer.DARK_TEXT_LUMINANCE_THRESHOLD)
        assertTrue(analysis.overallLuminance >= WallpaperColorAnalyzer.DARK_THEME_LUMINANCE_THRESHOLD)
    }

    @Test
    fun brightCenterDiskWithDarkTopStripKeepsWhiteStatusBarIcons() {
        // GL row 0 is bottom; rows 27..31 are the top 16% status-bar strip.
        val frame = buildFrame { x, y ->
            if (y in 6..25 && x in 4..27) {
                0xFFFFFFFF.toInt()
            } else {
                0xFF080A10.toInt()
            }
        }
        val analysis = WallpaperColorAnalyzer.analyze(frame, 32, 32)

        assertFalse(analysis.supportsDarkText)
        assertTrue(analysis.topStripLuminance < 0.05f)
    }

    @Test
    fun darkBottomWithBrightWhiteTopStripSupportsDarkText() {
        // GL row 0 is bottom; rows 27..31 are the top 16% status-bar strip.
        val frame = buildFrame { _, y ->
            if (y in 27..31) {
                0xFFFFFFFF.toInt()
            } else {
                0xFF080A10.toInt()
            }
        }
        val analysis = WallpaperColorAnalyzer.analyze(frame, 32, 32)

        assertTrue(analysis.supportsDarkText)
        assertTrue(analysis.topStripLuminance >= 0.99f)
        assertTrue(analysis.supportsDarkTheme)
    }

    @Test
    fun meaningfulDifferenceIgnoresSmallShimmerAndDetectsContrastOrPaletteChange() {
        val base = WallpaperColorAnalysis(
            primaryArgb = 0xFF101820.toInt(),
            secondaryArgb = 0xFF304050.toInt(),
            tertiaryArgb = 0xFF506070.toInt(),
            topStripLuminance = 0.02f,
            overallLuminance = 0.08f,
            supportsDarkText = false,
            supportsDarkTheme = true,
        )
        val tinyShimmer = base.copy(
            primaryArgb = 0xFF121A22.toInt(),
            secondaryArgb = 0xFF314151.toInt(),
            tertiaryArgb = 0xFF516171.toInt(),
        )
        val flippedContrast = base.copy(supportsDarkText = true)
        val shiftedPalette = base.copy(secondaryArgb = 0xFFE07030.toInt())

        assertTrue(WallpaperColorAnalyzer.isMeaningfullyDifferent(null, base))
        assertFalse(WallpaperColorAnalyzer.isMeaningfullyDifferent(base, tinyShimmer))
        assertTrue(WallpaperColorAnalyzer.isMeaningfullyDifferent(base, flippedContrast))
        assertTrue(WallpaperColorAnalyzer.isMeaningfullyDifferent(base, shiftedPalette))
    }
}
