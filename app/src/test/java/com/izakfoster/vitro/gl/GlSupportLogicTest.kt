package com.izakfoster.vitro.gl

import com.izakfoster.vitro.core.Clock
import com.izakfoster.vitro.pkg.model.ColorMath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GlSupportLogicTest {

    private class FakeClock(var nanos: Long = 0L) : Clock {
        override fun monotonicNanos(): Long = nanos
        override fun currentTimeMillis(): Long = nanos / 1_000_000L
        fun advanceSec(sec: Long) {
            nanos += sec * 1_000_000_000L
        }
    }

    @Test
    fun hdrCandidateLadderFollowsExtensionRequirements() {
        // EXT_color_buffer_float supports both RGBA16F and R11F_G11F_B10F before RGBA8
        assertEquals(
            listOf(HdrFormat.RGBA16F, HdrFormat.R11F_G11F_B10F, HdrFormat.RGBA8),
            GlCaps.candidateHdrFormats(setOf("GL_EXT_color_buffer_float")),
        )

        // EXT_color_buffer_half_float supports RGBA16F only (not R11F_G11F_B10F) before RGBA8
        assertEquals(
            listOf(HdrFormat.RGBA16F, HdrFormat.RGBA8),
            GlCaps.candidateHdrFormats(setOf("GL_EXT_color_buffer_half_float")),
        )

        // No float color buffer extension -> RGBA8 LDR fallback only
        assertEquals(
            listOf(HdrFormat.RGBA8),
            GlCaps.candidateHdrFormats(emptySet()),
        )
    }

    @Test
    fun softwareRendererDetectionMatchesBlueprintRenderers() {
        assertTrue(GlCaps.isSoftwareRendererName("Google SwiftShader"))
        assertTrue(GlCaps.isSoftwareRendererName("Android Emulator OpenGL ES Translator (SwiftShader)"))
        assertTrue(GlCaps.isSoftwareRendererName("llvmpipe (LLVM 15.0.7, 256 bits)"))
        assertFalse(GlCaps.isSoftwareRendererName("Adreno (TM) 750"))
        assertFalse(GlCaps.isSoftwareRendererName("Mali-G720-Immortalis MC12"))
    }

    @Test
    fun contextRecoveryTrackerAllowsThreeRebuildsIn60SecondsAndTripsOnFourth() {
        val clock = FakeClock(10_000_000_000L)
        val tracker = ContextRecoveryTracker(clock)

        assertTrue(tracker.recordRebuildAndShouldRetry()) // 1st
        clock.advanceSec(10)
        assertTrue(tracker.recordRebuildAndShouldRetry()) // 2nd
        clock.advanceSec(10)
        assertTrue(tracker.recordRebuildAndShouldRetry()) // 3rd
        clock.advanceSec(10)
        assertFalse(tracker.recordRebuildAndShouldRetry()) // 4th within 60 s -> fall back to Safe

        // Advance past the 60 s sliding window for the earliest rebuilds
        clock.advanceSec(61)
        assertTrue(tracker.recordRebuildAndShouldRetry())
    }

    @Test
    fun srgbHexToLinearConversionMatchesIec61966() {
        val black = ColorMath.srgbHexToLinear("#000000")
        assertEquals(0f, black.r, 1e-6f)
        assertEquals(0f, black.g, 1e-6f)
        assertEquals(0f, black.b, 1e-6f)

        val white = ColorMath.srgbHexToLinear("#FFFFFF")
        assertEquals(1f, white.r, 1e-6f)
        assertEquals(1f, white.g, 1e-6f)
        assertEquals(1f, white.b, 1e-6f)

        // sRGB 128/255 = 0.5019608 -> ((0.5019608 + 0.055)/1.055)^2.4 = 0.2158605
        val mid = ColorMath.srgbHexToLinear("#808080")
        assertEquals(0.21586f, mid.r, 1e-4f)
        assertEquals(0.21586f, mid.g, 1e-4f)
        assertEquals(0.21586f, mid.b, 1e-4f)
    }
}
