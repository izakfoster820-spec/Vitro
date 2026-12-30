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
        // Historical 60 FPS samples must be cleared rather than retroactively scored against 30 FPS.
        pacing.setTargetFps(30.0)
        val snap30Cleared = pacing.snapshot(isSustainedReady = true)
        assertEquals(30.0, snap30Cleared.targetFps, 1e-9)
        assertEquals(1000.0 / 30.0, snap30Cleared.targetIntervalMs, 1e-9)
        assertEquals(0, snap30Cleared.intervalSampleCount)
        assertEquals(0, snap30Cleared.swapSampleCount)
        assertNull(snap30Cleared.proxyIntervalP50Ms)
        assertNull(snap30Cleared.proxyIntervalP95Ms)
        assertNull(snap30Cleared.delayedFrameEstimatePercent)

        // Fresh 30 FPS frames (33.33 ms each) establish a new anchor and score 0 delayed frames.
        ts += 33_330_000L
        assertTrue(pacing.recordPresentedFrame(timestampNanos = ts, swapDurationNanos = 12_000_000L))
        repeat(4) {
            ts += 33_330_000L
            assertTrue(pacing.recordPresentedFrame(timestampNanos = ts, swapDurationNanos = 12_000_000L))
        }
        val snap30Measured = pacing.snapshot(isSustainedReady = true)
        assertEquals(4, snap30Measured.intervalSampleCount)
        assertEquals(0, snap30Measured.delayedFrameEstimateCount)
        assertEquals(0.0, snap30Measured.delayedFrameEstimatePercent!!, 1e-6)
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

    @Test
    fun display60HzWith60FpsTargetKeeps60FpsTargetUnder33MsMissedVsyncOverload() {
        val session = RenderInstrumentationSession(
            cpuTracker = CpuFrameStatsTracker(warmupTarget = 0, windowCapacity = 300, minSustainedSamples = 5),
        )
        session.updatePhysicalDisplayHz(60.0f)
        session.setTier(TierProfile.ULTRA)

        var ts = 1_000_000_000L
        repeat(40) {
            ts += 33_333_333L
            assertTrue(session.shouldDrawOnVsync(ts))
            session.markVsyncPresented(ts)
            assertTrue(session.cpuTracker.recordValidFrame(8_000_000L, 33_333_333L, ts))
            assertTrue(session.pacingTracker.recordPresentedFrame(ts, 25_000_000L, includeInSustainedWindow = true))
        }

        assertEquals(60.0f, session.physicalDisplayHz, 1e-4f)
        assertFalse(session.isDisplayHzFallback)
        assertEquals(60.0f, session.effectiveTargetFps, 1e-4f)

        val snap = session.pacingTracker.snapshot(isSustainedReady = true)
        assertEquals(60.0, snap.displayRefreshRateHz, 1e-4)
        assertFalse(snap.displayRefreshRateFallback)
        assertEquals(60.0, snap.targetFps, 1e-4)
        assertEquals(1000.0 / 60.0, snap.targetIntervalMs, 1e-4)
        assertEquals(39, snap.intervalSampleCount)
        assertEquals(39, snap.delayedFrameEstimateCount)
        assertEquals(100.0, snap.delayedFrameEstimatePercent!!, 1e-6)
    }

    @Test
    fun display120HzWith60FpsCapKeeps60FpsTargetUnder25MsOverload() {
        val session = RenderInstrumentationSession(
            cpuTracker = CpuFrameStatsTracker(warmupTarget = 0, windowCapacity = 300, minSustainedSamples = 5),
        )
        session.updatePhysicalDisplayHz(120.0f)
        session.setTier(TierProfile.BALANCED) // 60 FPS cap on 120 Hz display -> divisor 2 -> 60 FPS

        var ts = 1_000_000_000L
        repeat(40) {
            // 3 hardware vsyncs at 120 Hz = 25.0 ms (slightly > 1.5 * 16.667 ms threshold when 25.1 ms)
            ts += 25_100_000L
            assertTrue(session.shouldDrawOnVsync(ts))
            session.markVsyncPresented(ts)
            assertTrue(session.cpuTracker.recordValidFrame(7_000_000L, 25_100_000L, ts))
            assertTrue(session.pacingTracker.recordPresentedFrame(ts, 18_000_000L, includeInSustainedWindow = true))
        }

        assertEquals(120.0f, session.physicalDisplayHz, 1e-4f)
        assertEquals(60.0f, session.effectiveTargetFps, 1e-4f)

        val snap = session.pacingTracker.snapshot(isSustainedReady = true)
        assertEquals(120.0, snap.displayRefreshRateHz, 1e-4)
        assertEquals(60.0, snap.targetFps, 1e-4)
        assertEquals(39, snap.delayedFrameEstimateCount)
        assertEquals(100.0, snap.delayedFrameEstimatePercent!!, 1e-6)
    }

    @Test
    fun display120HzWith120FpsTargetUpdatesOnActualPhysicalRefreshRateChange() {
        var gpuResets = 0
        val session = RenderInstrumentationSession(
            cpuTracker = CpuFrameStatsTracker(warmupTarget = 0, windowCapacity = 300, minSustainedSamples = 3),
            onResetGpuStats = { gpuResets++ },
        )
        session.updatePhysicalDisplayHz(120.0f)
        session.setFpsCap(120)
        assertEquals(120.0f, session.effectiveTargetFps, 1e-4f)

        var ts = 1_000_000_000L
        repeat(10) {
            ts += 8_333_333L
            session.cpuTracker.recordValidFrame(2_000_000L, 8_333_333L, ts)
            session.pacingTracker.recordPresentedFrame(ts, 6_000_000L, includeInSustainedWindow = true)
        }
        assertEquals(9, session.pacingTracker.snapshot(isSustainedReady = true).intervalSampleCount)

        val resetsBefore = gpuResets
        assertTrue(session.updatePhysicalDisplayHz(60.0f))
        assertEquals(60.0f, session.physicalDisplayHz, 1e-4f)
        assertEquals(60.0f, session.effectiveTargetFps, 1e-4f)
        assertEquals(resetsBefore + 1, gpuResets)

        val afterChange = session.pacingTracker.snapshot(isSustainedReady = true)
        assertEquals(60.0, afterChange.displayRefreshRateHz, 1e-4)
        assertEquals(60.0, afterChange.targetFps, 1e-4)
        assertEquals(0, afterChange.intervalSampleCount)
        assertNull(afterChange.proxyIntervalP50Ms)
        assertEquals(0, session.cpuTracker.snapshot().sustainedSampleCount)
    }

    @Test
    fun missedChoreographerCallbacksNeverModifyPhysicalDisplayRefreshRate() {
        val session = RenderInstrumentationSession()
        session.updatePhysicalDisplayHz(90.0f)
        session.setTier(TierProfile.BALANCED) // 90 Hz / 2 = 45 FPS

        var ts = 1_000_000_000L
        val erraticDeltasMs = listOf(33.3, 50.0, 83.3, 44.4, 66.7, 99.0, 22.2, 55.5)
        repeat(5) {
            for (dtMs in erraticDeltasMs) {
                ts += (dtMs * 1_000_000.0).toLong()
                if (session.shouldDrawOnVsync(ts)) {
                    session.markVsyncPresented(ts)
                }
            }
        }

        assertEquals(90.0f, session.physicalDisplayHz, 1e-4f)
        assertEquals(45.0f, session.effectiveTargetFps, 1e-4f)
        assertFalse(session.isDisplayHzFallback)
    }

    @Test
    fun targetFpsChangeResetsHistoricalIntervalsWithoutArtificialTransitionSpike() {
        val pacing = FramePacingTracker(windowCapacity = 300, delayedThresholdMultiplier = 1.5)
        pacing.setTargetFps(30.0)

        var ts = 1_000_000_000L
        // Anchor + 5 frames at 30 FPS (33.33 ms intervals).
        repeat(6) {
            ts += 33_333_333L
            assertTrue(pacing.recordPresentedFrame(timestampNanos = ts, swapDurationNanos = 20_000_000L))
        }
        assertEquals(5, pacing.snapshot(isSustainedReady = true).intervalSampleCount)

        // Switch to 60 FPS: must clear old 33.33 ms intervals and break anchor continuity.
        assertTrue(pacing.setTargetFps(60.0))
        val immediatelyAfter = pacing.snapshot(isSustainedReady = true)
        assertEquals(0, immediatelyAfter.intervalSampleCount)
        assertEquals(0, immediatelyAfter.delayedFrameEstimateCount)
        assertNull(immediatelyAfter.delayedFrameEstimatePercent)

        // Next frame arrives 33.33 ms after the last 30 FPS frame (transition boundary),
        // followed by steady 16.67 ms frames. The boundary must NOT count as a delayed 60 FPS frame.
        ts += 33_333_333L
        assertTrue(pacing.recordPresentedFrame(timestampNanos = ts, swapDurationNanos = 8_000_000L))
        repeat(5) {
            ts += 16_666_667L
            assertTrue(pacing.recordPresentedFrame(timestampNanos = ts, swapDurationNanos = 8_000_000L))
        }

        val after60 = pacing.snapshot(isSustainedReady = true)
        assertEquals(5, after60.intervalSampleCount)
        assertEquals(0, after60.delayedFrameEstimateCount)
        assertEquals(0.0, after60.delayedFrameEstimatePercent!!, 1e-6)
        assertEquals(16.67, after60.proxyIntervalP50Ms!!, 0.05)
    }

    @Test
    fun missingOrInvalidDisplayRefreshRateUsesDocumented60HzFallback() {
        val session = RenderInstrumentationSession()
        session.updatePhysicalDisplayHz(120.0f)
        assertFalse(session.isDisplayHzFallback)
        assertEquals(120.0f, session.physicalDisplayHz, 1e-4f)

        for (invalid in listOf(null, 0f, -60f, Float.NaN, Float.POSITIVE_INFINITY, 5f, 5_000f)) {
            session.updatePhysicalDisplayHz(invalid)
            assertEquals(RenderInstrumentationSession.FALLBACK_DISPLAY_HZ, session.physicalDisplayHz, 1e-4f)
            assertTrue(session.isDisplayHzFallback)
            val snap = session.pacingTracker.snapshot(isSustainedReady = true)
            assertEquals(60.0, snap.displayRefreshRateHz, 1e-4)
            assertTrue(snap.displayRefreshRateFallback)
        }
    }

    @Test
    fun measurementSessionResetsOnlyOnActualDimensionChangeAndInvalidatingTransitions() {
        var gpuResets = 0
        val session = RenderInstrumentationSession(
            cpuTracker = CpuFrameStatsTracker(warmupTarget = 0, windowCapacity = 300, minSustainedSamples = 3),
            onResetGpuStats = { gpuResets++ },
        )

        fun seedSustainedFrames(startTs: Long): Long {
            var ts = startTs
            repeat(5) {
                ts += 16_666_667L
                session.cpuTracker.recordValidFrame(2_000_000L, 16_666_667L, ts)
                session.pacingTracker.recordPresentedFrame(ts, 12_000_000L, includeInSustainedWindow = true)
            }
            return ts
        }

        // Initial surface attachment initializes dimensions and resets.
        session.onSurfaceAttached(surfaceIdentity = 101, width = 1080, height = 2400)
        session.onPackageActivated(bloomActive = true)
        var ts = seedSustainedFrames(1_000_000_000L)
        assertEquals(MeasurementPhase.SUSTAINED_MEASUREMENT, session.cpuTracker.snapshot().phase)
        val resetsAfterSeed = gpuResets

        // Redundant resize with identical dimensions must NOT reset sustained stats.
        assertFalse(session.onSurfaceResized(1080, 2400))
        assertEquals(resetsAfterSeed, gpuResets)
        assertEquals(MeasurementPhase.SUSTAINED_MEASUREMENT, session.cpuTracker.snapshot().phase)
        assertEquals(5, session.cpuTracker.snapshot().sustainedSampleCount)

        // Actual dimension change (e.g. rotation / fold) MUST reset CPU, pacing, and GPU stats.
        assertTrue(session.onSurfaceResized(2400, 1080))
        assertEquals(resetsAfterSeed + 1, gpuResets)
        assertEquals(0, session.cpuTracker.snapshot().sustainedSampleCount)
        assertNull(session.cpuTracker.snapshot().p50Ms)
        assertEquals(0, session.pacingTracker.snapshot(isSustainedReady = true).intervalSampleCount)

        // Same bloom state applied again must NOT reset.
        ts = seedSustainedFrames(ts)
        val resetsBeforeNoopBloom = gpuResets
        assertFalse(session.onBloomStateApplied(bloomActive = true))
        assertEquals(resetsBeforeNoopBloom, gpuResets)
        assertEquals(5, session.cpuTracker.snapshot().sustainedSampleCount)

        // Effective Bloom active -> inactive transition MUST reset stats.
        assertTrue(session.onBloomStateApplied(bloomActive = false))
        assertEquals(resetsBeforeNoopBloom + 1, gpuResets)
        assertEquals(0, session.cpuTracker.snapshot().sustainedSampleCount)

        // Surface recreation with a new Surface identity MUST reset stats even at same dimensions.
        ts = seedSustainedFrames(ts)
        val resetsBeforeReattach = gpuResets
        session.onSurfaceAttached(surfaceIdentity = 202, width = 2400, height = 1080)
        assertEquals(resetsBeforeReattach + 1, gpuResets)
        assertEquals(0, session.cpuTracker.snapshot().sustainedSampleCount)

        // Invalidating state transition (ERROR / SAFE_MODE / FAILED / failed load) MUST reset stats.
        seedSustainedFrames(ts)
        val resetsBeforeError = gpuResets
        session.onInvalidatingStateTransition()
        assertEquals(resetsBeforeError + 1, gpuResets)
        assertEquals(0, session.cpuTracker.snapshot().sustainedSampleCount)
        assertNull(session.cpuTracker.snapshot().p50Ms)
        assertEquals(0, session.pacingTracker.snapshot(isSustainedReady = true).intervalSampleCount)
    }

    @Test
    fun tierIdentityChangeResetsStatsEvenWhenFpsCapIsUnchanged() {
        var gpuResets = 0
        val session = RenderInstrumentationSession(
            cpuTracker = CpuFrameStatsTracker(warmupTarget = 0, windowCapacity = 300, minSustainedSamples = 3),
            onResetGpuStats = { gpuResets++ },
        )
        session.updatePhysicalDisplayHz(60.0f)

        fun seedSustainedFrames(startTs: Long): Long {
            var ts = startTs
            repeat(5) {
                ts += 16_666_667L
                session.cpuTracker.recordValidFrame(3_000_000L, 16_666_667L, ts)
                session.pacingTracker.recordPresentedFrame(ts, 12_000_000L, includeInSustainedWindow = true)
            }
            return ts
        }

        // Default tier is BALANCED (fpsCap = 60). Reapplying BALANCED must NOT reset.
        assertEquals(TierProfile.BALANCED, session.activeTier)
        var ts = seedSustainedFrames(1_000_000_000L)
        val resetsAfterBalancedSeed = gpuResets
        assertFalse(session.setTier(TierProfile.BALANCED))
        assertEquals(resetsAfterBalancedSeed, gpuResets)
        assertEquals(5, session.cpuTracker.snapshot().sustainedSampleCount)
        assertEquals(4, session.pacingTracker.snapshot(isSustainedReady = true).intervalSampleCount)

        // BALANCED -> ULTRA shares fpsCap = 60, yet MUST reset CPU, pacing, and GPU stats.
        assertTrue(session.setTier(TierProfile.ULTRA))
        assertEquals(TierProfile.ULTRA, session.activeTier)
        assertEquals(60, session.fpsCap)
        assertEquals(60.0f, session.effectiveTargetFps, 1e-4f)
        assertEquals(resetsAfterBalancedSeed + 1, gpuResets)
        assertEquals(0, session.cpuTracker.snapshot().sustainedSampleCount)
        assertNull(session.cpuTracker.snapshot().p50Ms)
        assertEquals(0, session.pacingTracker.snapshot(isSustainedReady = true).intervalSampleCount)
        assertEquals(60.0, session.pacingTracker.snapshot(isSustainedReady = true).targetFps, 1e-4)

        // Reapplying ULTRA must NOT reset.
        ts = seedSustainedFrames(ts)
        val resetsAfterUltraSeed = gpuResets
        assertFalse(session.setTier(TierProfile.ULTRA))
        assertEquals(resetsAfterUltraSeed, gpuResets)
        assertEquals(5, session.cpuTracker.snapshot().sustainedSampleCount)

        // ULTRA -> BALANCED shares fpsCap = 60, yet MUST reset CPU, pacing, and GPU stats.
        assertTrue(session.setTier(TierProfile.BALANCED))
        assertEquals(TierProfile.BALANCED, session.activeTier)
        assertEquals(60, session.fpsCap)
        assertEquals(60.0f, session.effectiveTargetFps, 1e-4f)
        assertEquals(resetsAfterUltraSeed + 1, gpuResets)
        assertEquals(0, session.cpuTracker.snapshot().sustainedSampleCount)
        assertNull(session.cpuTracker.snapshot().p50Ms)
        assertEquals(0, session.pacingTracker.snapshot(isSustainedReady = true).intervalSampleCount)

        // Existing setFpsCap behavior: custom cap clears activeTier and resets only when cap changes.
        ts = seedSustainedFrames(ts)
        val resetsBeforeCap = gpuResets
        assertTrue(session.setFpsCap(120))
        assertNull(session.activeTier)
        assertEquals(120, session.fpsCap)
        assertEquals(resetsBeforeCap + 1, gpuResets)
        assertFalse(session.setFpsCap(120))

        // Restoring a TierProfile after custom FPS cap resets and rebinds activeTier.
        seedSustainedFrames(ts)
        val resetsBeforeRestore = gpuResets
        assertTrue(session.setTier(TierProfile.BALANCED))
        assertEquals(TierProfile.BALANCED, session.activeTier)
        assertEquals(60, session.fpsCap)
        assertEquals(resetsBeforeRestore + 1, gpuResets)
    }
}

