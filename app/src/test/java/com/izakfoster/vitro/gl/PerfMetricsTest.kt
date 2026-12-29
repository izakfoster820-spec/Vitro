package com.izakfoster.vitro.gl

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PerfMetricsTest {

    @Test
    fun nearestRankPercentilesMatchExactCeilFormula() {
        val window = RollingPercentileWindow(capacity = 300)
        // Insert 1..100 in reverse order to verify sorting.
        for (v in 100 downTo 1) {
            assertTrue(window.add(v.toDouble()))
        }

        // rank = ceil(p * 100) using 1-based indexing -> p50=50, p95=95, p99=99.
        val triplet = window.snapshotPercentiles()
        assertEquals(50.0, triplet.p50!!, 1e-9)
        assertEquals(95.0, triplet.p95!!, 1e-9)
        assertEquals(99.0, triplet.p99!!, 1e-9)

        // Small sample size N = 10 -> ceil(0.50*10)=5, ceil(0.95*10)=10, ceil(0.99*10)=10.
        val small = RollingPercentileWindow(capacity = 10)
        for (v in listOf(10.0, 2.0, 8.0, 4.0, 6.0, 1.0, 9.0, 3.0, 7.0, 5.0)) {
            small.add(v)
        }
        val smallTriplet = small.snapshotPercentiles()
        assertEquals(5.0, smallTriplet.p50!!, 1e-9)
        assertEquals(10.0, smallTriplet.p95!!, 1e-9)
        assertEquals(10.0, smallTriplet.p99!!, 1e-9)

        // Full 300-sample window -> ceil(0.50*300)=150, ceil(0.95*300)=285, ceil(0.99*300)=297.
        val full = RollingPercentileWindow(capacity = 300)
        for (v in 1..300) {
            full.add(v.toDouble())
        }
        val fullTriplet = full.snapshotPercentiles()
        assertEquals(150.0, fullTriplet.p50!!, 1e-9)
        assertEquals(285.0, fullTriplet.p95!!, 1e-9)
        assertEquals(297.0, fullTriplet.p99!!, 1e-9)
    }

    @Test
    fun rollingWindowEvictsOldestSamplesAtCapacity() {
        val window = RollingPercentileWindow(capacity = 5)
        // Push 5 large values that must be evicted once 5 small values arrive.
        repeat(5) { window.add(100.0) }
        assertEquals(5, window.count)
        assertEquals(100.0, window.percentile(0.50)!!, 1e-9)

        for (v in 1..5) {
            window.add(v.toDouble())
        }
        assertEquals(5, window.count)
        // Remaining values: [1, 2, 3, 4, 5] -> ceil(0.5*5)=3, ceil(0.95*5)=5.
        assertEquals(3.0, window.percentile(0.50)!!, 1e-9)
        assertEquals(5.0, window.percentile(0.95)!!, 1e-9)
    }

    @Test
    fun rollingWindowRejectsNegativeAndNonFiniteValues() {
        val window = RollingPercentileWindow(capacity = 10)
        assertFalse(window.add(-0.1))
        assertFalse(window.add(Double.NaN))
        assertFalse(window.add(Double.POSITIVE_INFINITY))
        assertFalse(window.add(Double.NEGATIVE_INFINITY))
        assertEquals(0, window.count)
        assertNull(window.percentile(0.50))
    }

    @Test
    fun cpuTrackerExcludesWarmupFramesAndDistinguishesAllThreePhases() {
        val tracker = CpuFrameStatsTracker(
            warmupTarget = 60,
            windowCapacity = 300,
            minSustainedSamples = 20,
        )

        // Before any valid frames -> INSUFFICIENT_DATA with null percentiles.
        val initial = tracker.snapshot()
        assertEquals(MeasurementPhase.INSUFFICIENT_DATA, initial.phase)
        assertNull(initial.p50Ms)
        assertNull(initial.p95Ms)
        assertNull(initial.p99Ms)
        assertNull(initial.elapsedSustainedMs)

        // Feed 59 warm-up frames with huge CPU work (99 ms) -> must stay WARMING_UP and never leak into sustained stats.
        var ts = 1_000_000_000L
        repeat(59) {
            assertTrue(tracker.recordValidFrame(cpuWorkNanos = 99_000_000L, totalFrameNanos = 100_000_000L, frameTimestampNanos = ts))
            ts += 16_666_667L
        }
        val midWarmup = tracker.snapshot()
        assertEquals(MeasurementPhase.WARMING_UP, midWarmup.phase)
        assertEquals(59, midWarmup.warmupCompleted)
        assertEquals(0, midWarmup.sustainedSampleCount)
        assertNull(midWarmup.p50Ms)

        // 60th warm-up frame completes warm-up, still 0 sustained samples -> INSUFFICIENT_DATA.
        assertTrue(tracker.recordValidFrame(cpuWorkNanos = 99_000_000L, totalFrameNanos = 100_000_000L, frameTimestampNanos = ts))
        ts += 16_666_667L
        assertTrue(tracker.isWarmupComplete)
        val postWarmupZero = tracker.snapshot()
        assertEquals(MeasurementPhase.INSUFFICIENT_DATA, postWarmupZero.phase)
        assertEquals(60, postWarmupZero.warmupCompleted)
        assertEquals(0, postWarmupZero.sustainedSampleCount)
        assertNull(postWarmupZero.p50Ms)

        // Feed 19 sustained frames (still below minSustainedSamples = 20) -> INSUFFICIENT_DATA.
        repeat(19) { idx ->
            val cpuNanos = (idx + 1) * 1_000_000L
            assertTrue(tracker.recordValidFrame(cpuWorkNanos = cpuNanos, totalFrameNanos = 16_000_000L, frameTimestampNanos = ts))
            ts += 16_000_000L
        }
        val belowMin = tracker.snapshot()
        assertEquals(MeasurementPhase.INSUFFICIENT_DATA, belowMin.phase)
        assertEquals(19, belowMin.sustainedSampleCount)
        assertNull(belowMin.p50Ms)

        // 20th sustained frame activates SUSTAINED_MEASUREMENT; none of the 99 ms warm-up frames are present.
        assertTrue(tracker.recordValidFrame(cpuWorkNanos = 20_000_000L, totalFrameNanos = 16_000_000L, frameTimestampNanos = ts))
        val sustained = tracker.snapshot()
        assertEquals(MeasurementPhase.SUSTAINED_MEASUREMENT, sustained.phase)
        assertEquals(20, sustained.sustainedSampleCount)
        // Sustained samples are 1..20 ms -> ceil(0.5*20)=10, ceil(0.95*20)=19, ceil(0.99*20)=20.
        assertEquals(10.0, sustained.p50Ms!!, 1e-6)
        assertEquals(19.0, sustained.p95Ms!!, 1e-6)
        assertEquals(20.0, sustained.p99Ms!!, 1e-6)
        assertNotNull(sustained.emaFrameAndSwapMs)
        assertEquals(19 * 16.0, sustained.elapsedSustainedMs!!, 1e-6)
    }

    @Test
    fun cpuTrackerRejectsInvalidFramesAndSeparatesEmaFromPercentiles() {
        val tracker = CpuFrameStatsTracker(
            warmupTarget = 0,
            windowCapacity = 300,
            minSustainedSamples = 5,
        )

        assertFalse(tracker.recordValidFrame(cpuWorkNanos = -1L, totalFrameNanos = 10_000_000L, frameTimestampNanos = 1_000L))
        assertFalse(tracker.recordValidFrame(cpuWorkNanos = 2_000_000L, totalFrameNanos = -5L, frameTimestampNanos = 2_000L))
        tracker.recordInvalidFrame()

        // Valid frames where CPU work is 2.0 ms but total frame+swap is 16.6 ms.
        var ts = 10_000_000L
        repeat(5) {
            assertTrue(tracker.recordValidFrame(cpuWorkNanos = 2_000_000L, totalFrameNanos = 16_600_000L, frameTimestampNanos = ts))
            ts += 16_600_000L
        }

        val snap = tracker.snapshot()
        assertEquals(MeasurementPhase.SUSTAINED_MEASUREMENT, snap.phase)
        assertEquals(3L, snap.invalidFrameCount)
        assertEquals(5, snap.sustainedSampleCount)
        assertEquals(2.0, snap.p50Ms!!, 1e-6)
        assertEquals(16.6, snap.emaFrameAndSwapMs!!, 1e-6)
    }

    @Test
    fun framePacingCalculatesProxyIntervalsTargetComparisonAndDelayedEstimate() {
        val pacing = FramePacingTracker(windowCapacity = 300, delayedThresholdMultiplier = 1.5)
        pacing.setTargetFps(60.0)

        // Anchor frame (swap took 10 ms).
        var ts = 1_000_000_000L
        assertTrue(pacing.recordPresentedFrame(timestampNanos = ts, swapDurationNanos = 10_000_000L))

        // 8 on-time frames (16.67 ms each) + 2 delayed frames (33.33 ms each > 1.5 * 16.67 ms = 25.0 ms).
        val intervalsMs = listOf(16.67, 16.67, 16.67, 16.67, 33.33, 16.67, 16.67, 16.67, 16.67, 33.33)
        for (dtMs in intervalsMs) {
            ts += (dtMs * 1_000_000.0).toLong()
            assertTrue(pacing.recordPresentedFrame(timestampNanos = ts, swapDurationNanos = 12_000_000L))
        }

        val snap = pacing.snapshot(isSustainedReady = true)
        assertEquals(PacingMeasurementSource.RENDER_LOOP_SWAP_PROXY, snap.source)
        assertFalse(snap.actualPresentationSupported)
        assertNull(snap.actualIntervalP50Ms)
        assertNull(snap.actualIntervalP95Ms)

        assertEquals(60.0, snap.targetFps, 1e-9)
        assertEquals(1000.0 / 60.0, snap.targetIntervalMs, 1e-9)
        assertEquals(10, snap.intervalSampleCount)
        assertEquals(16.67, snap.proxyIntervalP50Ms!!, 0.01)
        assertEquals(33.33, snap.proxyIntervalP95Ms!!, 0.01)
        assertEquals(12.0, snap.swapDurationP50Ms!!, 0.01)
        assertEquals(2, snap.delayedFrameEstimateCount)
        assertEquals(20.0, snap.delayedFrameEstimatePercent!!, 1e-6)

        // Switching tier target to 30 FPS (targetInterval = 33.333 ms -> threshold = 50.0 ms):
        // The 33.33 ms frames are no longer delayed relative to 30 FPS.
        pacing.setTargetFps(30.0)
        val snap30 = pacing.snapshot(isSustainedReady = true)
        assertEquals(1000.0 / 30.0, snap30.targetIntervalMs, 1e-9)
        assertEquals(0, snap30.delayedFrameEstimateCount)
        assertEquals(0.0, snap30.delayedFrameEstimatePercent!!, 1e-6)
    }

    @Test
    fun framePacingRejectsInvalidTimestampsAndRespectsDiscontinuities() {
        val pacing = FramePacingTracker()
        pacing.setTargetFps(60.0)

        // Zero and negative timestamps are rejected.
        assertFalse(pacing.recordPresentedFrame(timestampNanos = 0L, swapDurationNanos = 5_000_000L))
        assertFalse(pacing.recordPresentedFrame(timestampNanos = -100L, swapDurationNanos = 5_000_000L))

        // Valid anchor, then duplicate & backward timestamps are rejected.
        assertTrue(pacing.recordPresentedFrame(timestampNanos = 100_000_000L, swapDurationNanos = 5_000_000L))
        assertFalse(pacing.recordPresentedFrame(timestampNanos = 100_000_000L, swapDurationNanos = 5_000_000L))
        assertFalse(pacing.recordPresentedFrame(timestampNanos = 90_000_000L, swapDurationNanos = 5_000_000L))

        // Valid interval (16 ms).
        assertTrue(pacing.recordPresentedFrame(timestampNanos = 116_000_000L, swapDurationNanos = 6_000_000L))

        // Pause discontinuity (5 seconds pass) must NOT create a 5000 ms frame interval.
        pacing.onDiscontinuity()
        assertTrue(pacing.recordPresentedFrame(timestampNanos = 5_116_000_000L, swapDurationNanos = 6_000_000L))
        assertTrue(pacing.recordPresentedFrame(timestampNanos = 5_132_000_000L, swapDurationNanos = 6_000_000L))

        val snap = pacing.snapshot(isSustainedReady = true)
        assertEquals(4L, snap.invalidTimestampCount)
        assertEquals(2, snap.intervalSampleCount)
        assertEquals(16.0, snap.proxyIntervalP50Ms!!, 1e-6)
        assertEquals(16.0, snap.proxyIntervalP95Ms!!, 1e-6)
    }
}
