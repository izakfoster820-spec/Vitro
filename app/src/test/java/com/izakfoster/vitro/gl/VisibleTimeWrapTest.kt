package com.izakfoster.vitro.gl

import org.junit.Assert.assertEquals
import org.junit.Test

class VisibleTimeWrapTest {

    @Test
    fun gateOpenDoesNotWrapBelowSoftLimitAndWrapsAtOrAboveSoftLimit() {
        assertEquals(3_599.5f, RenderThread.wrapVisibleTimeOnGateOpen(3_599.5f), 0f)
        assertEquals(0f, RenderThread.wrapVisibleTimeOnGateOpen(3_600f), 0f)
        assertEquals(0f, RenderThread.wrapVisibleTimeOnGateOpen(5_000f), 0f)
    }

    @Test
    fun continuousAdvanceDoesNotWrapAtSoftLimitAndHardWrapsAtFourHours() {
        val pastSoft = RenderThread.advanceVisibleTime(3_599.9f, 0.2)
        assertEquals(3_600.1f, pastSoft, 1e-3f)

        val hardWrapped = RenderThread.advanceVisibleTime(14_399.95f, 0.15)
        assertEquals(0.10f, hardWrapped, 1e-2f)

        // Large dt is clamped to 0.25 s.
        val clamped = RenderThread.advanceVisibleTime(10f, 5.0)
        assertEquals(10.25f, clamped, 1e-4f)
    }
}
