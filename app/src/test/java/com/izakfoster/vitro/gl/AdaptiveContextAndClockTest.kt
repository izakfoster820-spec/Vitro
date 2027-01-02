package com.izakfoster.vitro.gl

import com.izakfoster.vitro.core.MonotonicClock
import com.izakfoster.vitro.core.MonotonicTime
import com.izakfoster.vitro.pkg.model.RenderPathId
import com.izakfoster.vitro.signals.ThermalLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AdaptiveContextAndClockTest {

    private class FakeMonotonicClock(var nanos: Long) : MonotonicClock {
        override fun monotonicNanos(): Long = nanos
    }

    @Test
    fun wrapSafeMonotonicComparisonsHandleLongWraparoundAndEquality() {
        val beforeWrap = Long.MAX_VALUE - MonotonicTime.msToNanos(5L)
        val afterWrap = beforeWrap + MonotonicTime.msToNanos(10L)

        assertTrue(MonotonicTime.isAfter(afterWrap, beforeWrap))
        assertTrue(MonotonicTime.isAtOrAfter(afterWrap, beforeWrap))
        assertTrue(MonotonicTime.isBefore(beforeWrap, afterWrap))
        assertTrue(MonotonicTime.isAtOrBefore(beforeWrap, afterWrap))
        assertEquals(MonotonicTime.msToNanos(10L), MonotonicTime.elapsedNanos(beforeWrap, afterWrap))

        assertTrue(MonotonicTime.isAtOrAfter(beforeWrap, beforeWrap))
        assertTrue(MonotonicTime.isAtOrBefore(beforeWrap, beforeWrap))
        assertFalse(MonotonicTime.isAfter(beforeWrap, beforeWrap))
        assertFalse(MonotonicTime.isBefore(beforeWrap, beforeWrap))
    }

    @Test
    fun deepSleepJumpExpiresCooldownAndDegradedStreakTtlAcrossWrapBoundary() {
        val initial = Long.MAX_VALUE - MonotonicTime.msToNanos(2_000L)
        val clock = FakeMonotonicClock(initial)
        val key = AdaptiveContextKey.create(
            packageId = "sleep-pkg",
            packageContentHash = "c".repeat(64),
            glVendor = "Vendor",
            glRenderer = "Renderer",
            glVersion = "ES 3.2",
            effectiveTier = TierProfile.ULTRA,
            widthPx = 1080,
            heightPx = 2400,
        )
        val ctx = ActiveAdaptiveContext("sleep-pkg", "c".repeat(64), RenderPathId.HIGH, TierProfile.ULTRA, key)
        val controller = AdaptiveController(clock)
        controller.setAutoAdaptive(true, clock.nanos)
        controller.setActiveContext(ctx, clock.nanos)

        // Add 2 degraded windows and start thermal cooldown right before Long.MAX_VALUE wraparound.
        controller.onWindowSummary(
            RuntimeHealthWindowSummary(
                engineRole = EngineRole.LIVE,
                packageId = ctx.packageId,
                packageContentHash = ctx.packageContentHash,
                activePath = ctx.activePath,
                effectiveTier = ctx.effectiveTier,
                contextKey = ctx.contextKey,
                windowStartNanos = initial,
                windowEndNanos = initial + MonotonicTime.msToNanos(5_000L),
                classification = RuntimeHealthWindowClass.DEGRADED,
            ),
        )
        controller.onThermalLevelChanged(ThermalLevel.MODERATE, initial + MonotonicTime.msToNanos(5_000L))
        controller.onThermalLevelChanged(ThermalLevel.LIGHT, initial + MonotonicTime.msToNanos(6_000L))

        // Simulate 4-hour deep sleep jump.
        val afterSleep = initial + MonotonicTime.msToNanos(4L * 3_600_000L)
        clock.nanos = afterSleep
        val snap = controller.snapshot(afterSleep)
        assertEquals(ThermalAdaptiveState.THERMAL_VERIFYING, snap.thermalAdaptiveState)
        assertEquals(0, snap.activeDegradedStreakCount)
    }

    @Test
    fun adaptiveContextKeyEqualityDistinguishesAllStableIdentityFieldsAndNormalizesOrientation() {
        val base = AdaptiveContextKey.create(
            packageId = "horizon",
            packageContentHash = "0".repeat(64),
            glVendor = "Qualcomm",
            glRenderer = "Adreno 750",
            glVersion = "OpenGL ES 3.2",
            effectiveTier = TierProfile.BALANCED,
            effectiveTierFpsCap = 60,
            widthPx = 1080,
            heightPx = 2400,
        )
        val rotated = AdaptiveContextKey.create(
            packageId = "horizon",
            packageContentHash = "0".repeat(64),
            glVendor = "Qualcomm",
            glRenderer = "Adreno 750",
            glVersion = "OpenGL ES 3.2",
            effectiveTier = TierProfile.BALANCED,
            effectiveTierFpsCap = 60,
            widthPx = 2400,
            heightPx = 1080,
        )
        assertEquals(base, rotated)
        assertEquals(1080, base.shortEdgePx)
        assertEquals(2400, base.longEdgePx)

        // Different packageId
        assertNotEquals(base, base.copy(packageId = "aurora"))
        // Different content hash
        assertNotEquals(base, base.copy(packageContentHash = "1".repeat(64)))
        // Different GL identities
        assertNotEquals(base, base.copy(glVendor = "ARM"))
        assertNotEquals(base, base.copy(glRenderer = "Mali"))
        assertNotEquals(base, base.copy(glVersion = "OpenGL ES 3.0"))
        // Different effectiveTier even though BALANCED and ULTRA share fpsCap = 60
        assertEquals(TierProfile.BALANCED.fpsCap, TierProfile.ULTRA.fpsCap)
        assertNotEquals(base, base.copy(effectiveTier = TierProfile.ULTRA, effectiveTierFpsCap = 60))
        // Different fpsCap
        assertNotEquals(base, base.copy(effectiveTierFpsCap = 30))
        // Different dimensions
        assertNotEquals(base, base.copy(shortEdgePx = 720, longEdgePx = 1600))
    }

    @Test
    fun refreshRateTransitionDoesNotInvalidateContextOrEarlierEligibleSummaries() {
        val start = 50_000_000_000L
        val controller = AdaptiveController(FakeMonotonicClock(start))
        controller.setAutoAdaptive(true, start)
        val key = AdaptiveContextKey.create(
            packageId = "vrr-pkg",
            packageContentHash = "d".repeat(64),
            glVendor = "ARM",
            glRenderer = "Mali",
            glVersion = "ES 3.2",
            effectiveTier = TierProfile.ULTRA,
            widthPx = 1080,
            heightPx = 2400,
        )
        val ctx = ActiveAdaptiveContext("vrr-pkg", "d".repeat(64), RenderPathId.HIGH, TierProfile.ULTRA, key)
        controller.setActiveContext(ctx, start)
        controller.onDisplayRefreshTransition()

        val result = controller.onWindowSummary(
            RuntimeHealthWindowSummary(
                engineRole = EngineRole.LIVE,
                packageId = ctx.packageId,
                packageContentHash = ctx.packageContentHash,
                activePath = ctx.activePath,
                effectiveTier = ctx.effectiveTier,
                contextKey = ctx.contextKey,
                windowStartNanos = start,
                windowEndNanos = start + MonotonicTime.msToNanos(5_000L),
                classification = RuntimeHealthWindowClass.HEALTHY,
            ),
        )
        assertTrue(result is SummaryProcessResult.Accepted)

        // Explicit invalidation rejects summaries whose start precedes invalidation timestamp.
        val invalidationTs = start + MonotonicTime.msToNanos(10_000L)
        controller.invalidateContext(invalidationTs)
        val rejected = controller.onWindowSummary(
            RuntimeHealthWindowSummary(
                engineRole = EngineRole.LIVE,
                packageId = ctx.packageId,
                packageContentHash = ctx.packageContentHash,
                activePath = ctx.activePath,
                effectiveTier = ctx.effectiveTier,
                contextKey = ctx.contextKey,
                windowStartNanos = invalidationTs - 1L,
                windowEndNanos = invalidationTs + MonotonicTime.msToNanos(5_000L),
                classification = RuntimeHealthWindowClass.DEGRADED,
            ),
        )
        assertEquals(SummaryProcessResult.Rejected(SummaryRejectionReason.BEFORE_CONTEXT_INVALIDATION), rejected)
    }
}
