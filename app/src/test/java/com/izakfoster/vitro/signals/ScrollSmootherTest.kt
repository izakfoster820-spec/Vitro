package com.izakfoster.vitro.signals

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScrollSmootherTest {

    @Test
    fun stuckConstantOffsetRemainsNeutral() {
        val smoother = ScrollSmoother()
        // Zero step is ignored
        smoother.onOffset(0.0f, xOffsetStep = 0.0f)
        smoother.onOffset(1.0f, xOffsetStep = 0.0f)
        assertFalse(smoother.isLauncherProven())
        assertEquals(0.5f, smoother.step(0.1f), 1e-6f)

        // Valid step but constant offset stays neutral
        repeat(20) {
            smoother.onOffset(0.0f, xOffsetStep = 0.5f)
            assertEquals(0.5f, smoother.step(1f / 60f), 1e-6f)
        }
        assertFalse(smoother.isLauncherProven())
    }

    @Test
    fun realChangingOffsetsTrackSmoothlyWithoutOvershoot() {
        val smoother = ScrollSmoother()
        // Two-page launcher reports xOffsetStep = 1.0f
        smoother.onOffset(0.0f, xOffsetStep = 1.0f)
        assertFalse(smoother.isLauncherProven())
        smoother.onOffset(1.0f, xOffsetStep = 1.0f)
        assertTrue(smoother.isLauncherProven())

        var prev = 0.5f
        for (i in 0 until 120) {
            val current = smoother.step(1f / 60f, enabled = true)
            assertTrue("Expected monotonic increase: $prev -> $current", current >= prev - 1e-6f)
            assertTrue("Expected no overshoot past 1.0: $current", current <= 1.0f + 1e-6f)
            prev = current
        }
        assertEquals(1.0f, prev, 1e-3f)
    }

    @Test
    fun disabledOrPreviewForcesNeutralHalf() {
        val smoother = ScrollSmoother()
        smoother.onOffset(0.0f, xOffsetStep = 0.5f)
        smoother.onOffset(0.25f, xOffsetStep = 0.5f)
        assertTrue(smoother.isLauncherProven())

        val moved = smoother.step(0.2f, enabled = true)
        assertTrue(moved < 0.5f)

        val forced = smoother.step(1f / 60f, enabled = false)
        assertEquals(0.5f, forced, 0f)
        assertEquals(0.5f, smoother.sampleAt(1_000_000_000L, enabled = false), 0f)
    }
}
