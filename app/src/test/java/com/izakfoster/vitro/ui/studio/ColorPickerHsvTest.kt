package com.izakfoster.vitro.ui.studio

import com.izakfoster.vitro.ui.studio.controls.HsvColor
import org.junit.Assert.assertEquals
import org.junit.Test

class ColorPickerHsvTest {

    @Test
    fun syncExternalHex_preservesExactLocalHsvWhenRgbMatches() {
        val local = HsvColor.Hsv(hue = 232.7f, saturation = 0.88f, value = 0.73f)
        val matchingHex = HsvColor.hsvToHex(local.hue, local.saturation, local.value)

        val synced = HsvColor.syncExternalHex(local, matchingHex)

        assertEquals(local, synced)
    }

    @Test
    fun syncExternalHex_preservesHueAtPureBlackWhiteAndGray() {
        val blueHue = HsvColor.Hsv(hue = 228f, saturation = 0.85f, value = 0.75f)

        val black = HsvColor.syncExternalHex(blueHue, "#000000")
        assertEquals(228f, black.hue, 1e-4f)
        assertEquals(0f, black.value, 1e-4f)

        val white = HsvColor.syncExternalHex(blueHue, "#FFFFFF")
        assertEquals(228f, white.hue, 1e-4f)
        assertEquals(0f, white.saturation, 1e-4f)
        assertEquals(1f, white.value, 1e-4f)

        val gray = HsvColor.syncExternalHex(blueHue, "#808080")
        assertEquals(228f, gray.hue, 1e-4f)
        assertEquals(0f, gray.saturation, 1e-4f)
    }

    @Test
    fun syncExternalHex_updatesHueForDistinctChromaticColor() {
        val orange = HsvColor.hexToHsv("#D96B27")

        val synced = HsvColor.syncExternalHex(orange, "#1529BB")

        assertEquals("#1529BB", HsvColor.hsvToHex(synced.hue, synced.saturation, synced.value))
        assertEquals(232.77f, synced.hue, 0.5f)
    }

    @Test
    fun syncExternalHex_ignoresInvalidHex() {
        val local = HsvColor.Hsv(hue = 210f, saturation = 0.6f, value = 0.9f)

        assertEquals(local, HsvColor.syncExternalHex(local, "not-a-hex"))
    }
}
