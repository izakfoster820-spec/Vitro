package com.izakfoster.vitro.gl

import org.junit.Assert.assertEquals
import org.junit.Test

class TierProfileTest {

    @Test
    fun tierTableMatchesBlueprintExactValues() {
        assertEquals(0.55f, TierProfile.BATTERY.sceneScale, 1e-6f)
        assertEquals(30, TierProfile.BATTERY.fpsCap)
        assertEquals(3, TierProfile.BATTERY.bloomLevels)
        assertEquals(5, TierProfile.BATTERY.totalBloomPasses)
        assertEquals(0, TierProfile.BATTERY.uQuality)

        assertEquals(0.75f, TierProfile.BALANCED.sceneScale, 1e-6f)
        assertEquals(60, TierProfile.BALANCED.fpsCap)
        assertEquals(5, TierProfile.BALANCED.bloomLevels)
        assertEquals(9, TierProfile.BALANCED.totalBloomPasses)
        assertEquals(1, TierProfile.BALANCED.uQuality)

        assertEquals(1.00f, TierProfile.ULTRA.sceneScale, 1e-6f)
        assertEquals(60, TierProfile.ULTRA.fpsCap)
        assertEquals(6, TierProfile.ULTRA.bloomLevels)
        assertEquals(11, TierProfile.ULTRA.totalBloomPasses)
        assertEquals(2, TierProfile.ULTRA.uQuality)
    }

    @Test
    fun effectiveFpsDivisorPacingMatchesBlueprintRates() {
        // 60 FPS cap cases from §3.4 / B3
        assertEquals(60f, TierProfile.effectiveFps(60f, 60), 0.01f)
        assertEquals(45f, TierProfile.effectiveFps(90f, 60), 0.01f)
        assertEquals(60f, TierProfile.effectiveFps(120f, 60), 0.01f)
        assertEquals(48f, TierProfile.effectiveFps(144f, 60), 0.01f)

        // 30 FPS cap cases (Battery)
        assertEquals(30f, TierProfile.effectiveFps(60f, 30), 0.01f)
        assertEquals(30f, TierProfile.effectiveFps(90f, 30), 0.01f)
        assertEquals(30f, TierProfile.effectiveFps(120f, 30), 0.01f)
        assertEquals(28.8f, TierProfile.effectiveFps(144f, 30), 0.01f)

        // Slight hardware refresh-rate jitter must not drop divisor
        assertEquals(60.000004f, TierProfile.effectiveFps(60.000004f, 60), 0.01f)
        assertEquals(60.000005f, TierProfile.effectiveFps(120.00001f, 60), 0.01f)

        // Refresh rate below cap keeps divisor 1
        assertEquals(30f, TierProfile.effectiveFps(30f, 60), 0.01f)
    }

    @Test
    fun sceneSizeScalesPerAxisAndCapsShortEdgeAt1440() {
        // Standard 1080x2400 phone
        assertEquals(SizePx(594, 1320), TierProfile.BATTERY.sceneSize(1080, 2400))
        assertEquals(SizePx(810, 1800), TierProfile.BALANCED.sceneSize(1080, 2400))
        assertEquals(SizePx(1080, 2400), TierProfile.ULTRA.sceneSize(1080, 2400))

        // 1440p phone stays at 1440 short edge
        assertEquals(SizePx(1440, 3200), TierProfile.ULTRA.sceneSize(1440, 3200))

        // >1440 short edge portrait & landscape are capped to 1440 short edge
        assertEquals(SizePx(1440, 2880), TierProfile.ULTRA.sceneSize(1600, 3200))
        assertEquals(SizePx(2880, 1440), TierProfile.ULTRA.sceneSize(3200, 1600))
    }

    @Test
    fun bloomMipSizesFollowExactHalfFloorWithMinOneForOddDimensions() {
        // Battery: 3 levels starting at 1/2
        assertEquals(
            listOf(SizePx(540, 1200), SizePx(270, 600), SizePx(135, 300)),
            TierProfile.BATTERY.bloomMipSizes(1080, 2400),
        )

        // Odd dimensions: max(1, prev / 2) at each step
        assertEquals(
            listOf(
                SizePx(540, 1200),
                SizePx(270, 600),
                SizePx(135, 300),
                SizePx(67, 150),
                SizePx(33, 75),
                SizePx(16, 37),
            ),
            TierProfile.ULTRA.bloomMipSizes(1081, 2401),
        )

        // Balanced: 5 levels on Battery-scaled odd width
        assertEquals(
            listOf(
                SizePx(297, 660),
                SizePx(148, 330),
                SizePx(74, 165),
                SizePx(37, 82),
                SizePx(18, 41),
            ),
            TierProfile.BALANCED.bloomMipSizes(595, 1321),
        )

        // Very small surface clamps to 1x1 rather than 0
        assertEquals(
            listOf(
                SizePx(2, 1),
                SizePx(1, 1),
                SizePx(1, 1),
                SizePx(1, 1),
                SizePx(1, 1),
                SizePx(1, 1),
            ),
            TierProfile.ULTRA.bloomMipSizes(4, 3),
        )
    }
}
