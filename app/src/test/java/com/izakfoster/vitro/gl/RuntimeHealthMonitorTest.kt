package com.izakfoster.vitro.gl

import com.izakfoster.vitro.core.MonotonicClock
import com.izakfoster.vitro.core.MonotonicTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RuntimeHealthMonitorTest {

    private class FakeMonotonicClock(var nanos: Long = 10_000_000_000L) : MonotonicClock {
        override fun monotonicNanos(): Long = nanos
    }

    @Test
    fun warmupCompletesViaNormalOrFallbackRuleAt3To10Fps() {
        val cases = listOf(
            3 to 3_000L,  // fallback: 9 frames @ 3000ms >= 3
            4 to 3_000L,  // fallback: 12 frames @ 3000ms >= 3
            6 to 2_500L,  // normal: 15 frames @ 2500ms >= 15 (>= 2000ms)
            8 to 2_000L,  // normal: 16 frames @ 2000ms >= 15
            10 to 2_000L, // normal: 20 frames @ 2000ms >= 15
        )

        for ((fps, expectedCompleteMs) in cases) {
            val clock = FakeMonotonicClock()
            val acc = RuntimeHealthAccumulator(clock)
            acc.startSession(clock.nanos)
            val intervalMs = 1000.0 / fps.toDouble()
            val intervalNanos = (intervalMs * MonotonicTime.NANOS_PER_MS).toLong()

            var completedAtMs: Long? = null
            for (i in 1..60) {
                clock.nanos += intervalNanos
                val elapsedMs = i * intervalMs
                val result = acc.recordSample(
                    RuntimeFrameSample(
                        timestampNanos = clock.nanos,
                        actualIntervalMs = intervalMs,
                        targetIntervalMs = intervalMs,
                    ),
                )
                assertNull("Warmup or early window should not emit at $fps fps frame $i", result)
                if (acc.isWarmupComplete && completedAtMs == null) {
                    completedAtMs = elapsedMs.toLong()
                    break
                }
            }
            assertNotNull("Expected warmup completion at $fps FPS", completedAtMs)
            assertTrue(
                "Expected completion near ${expectedCompleteMs}ms for $fps FPS, got ${completedAtMs}ms",
                kotlin.math.abs(completedAtMs!! - expectedCompleteMs) <= (1000.0 / fps).toLong() + 2L,
            )
            assertEquals("Warmup-completing frame must not enter first window", 0, acc.currentWindowSampleCount)
        }
    }

    @Test
    fun zeroToTwoValidFramesAfterThreeSecondsStayIncompleteAndNeverClassify() {
        for (frameCount in 0..2) {
            val clock = FakeMonotonicClock(nanos = 1_000_000_000L)
            val start = clock.nanos
            val acc = RuntimeHealthAccumulator(clock)
            acc.startSession(start)

            var emitted: RuntimeHealthWindow? = null
            for (i in 1..frameCount) {
                val ts = start + MonotonicTime.msToNanos(2_000L * i)
                clock.nanos = ts
                emitted = acc.recordSample(
                    RuntimeFrameSample(
                        timestampNanos = ts,
                        actualIntervalMs = 2_000.0,
                        targetIntervalMs = 16.6667,
                    ),
                )
                assertNull(emitted)
            }
            assertFalse("Warmup must remain incomplete for $frameCount frames", acc.isWarmupComplete)
            assertEquals(frameCount, acc.warmupValidFrames)
            assertEquals(0, acc.currentWindowSampleCount)
        }
    }

    @Test
    fun warmupCompletingFrameEstablishesBoundaryAndIsExcludedFromFirstWindow() {
        val clock = FakeMonotonicClock(nanos = 5_000_000_000L)
        val start = clock.nanos
        val acc = RuntimeHealthAccumulator(clock)
        acc.startSession(start)

        // Feed 14 frames up to 2,000 ms -> still incomplete.
        for (i in 1..14) {
            val ts = start + MonotonicTime.msToNanos(140L * i)
            assertNull(acc.recordSample(RuntimeFrameSample(ts, 140.0, 140.0)))
        }
        assertFalse(acc.isWarmupComplete)
        assertEquals(14, acc.warmupValidFrames)

        // Frame 15 at exactly 2,000 ms completes warmup ONLY.
        val boundaryTs = start + MonotonicTime.msToNanos(2_000L)
        assertNull(acc.recordSample(RuntimeFrameSample(boundaryTs, 40.0, 40.0)))
        assertTrue(acc.isWarmupComplete)
        assertEquals(15, acc.warmupValidFrames)
        assertEquals(0, acc.currentWindowSampleCount)

        // Next 24 frames over 5,000 ms must NOT complete window yet (only 24 samples, not 25).
        for (i in 1..24) {
            val ts = boundaryTs + MonotonicTime.msToNanos(200L * i)
            assertNull(acc.recordSample(RuntimeFrameSample(ts, 200.0, 200.0)))
        }
        assertEquals(24, acc.currentWindowSampleCount)

        // 25th post-warmup frame at 5,000 ms emits window starting exactly at boundaryTs.
        val endTs = boundaryTs + MonotonicTime.msToNanos(5_000L)
        val window = acc.recordSample(RuntimeFrameSample(endTs, 200.0, 200.0))
        assertNotNull(window)
        assertEquals(boundaryTs, window!!.windowStartNanos)
        assertEquals(endTs, window.windowEndNanos)
        assertEquals(25, window.sampleCount)
        assertEquals(0, window.delayedCount)
        assertEquals(1.0, window.normalizedPerfRatio, 1e-9)
        assertEquals(0.0, window.delayedFraction, 1e-9)
        assertEquals(RuntimeHealthWindowClass.HEALTHY, window.classification)
        assertEquals(0, acc.currentWindowSampleCount)
    }

    @Test
    fun windowsAreNonOverlappingAndRequireBothDurationAndSampleCount() {
        val start = 100_000_000_000L
        val acc = RuntimeHealthAccumulator(FakeMonotonicClock(start))
        acc.startSession(start)

        val boundaryTs = completeWarmupWith15Frames(acc, start)

        // 30 fast samples in 3,000 ms (< 5,000 ms) must not complete yet.
        for (i in 1..30) {
            val ts = boundaryTs + MonotonicTime.msToNanos(100L * i)
            assertNull(acc.recordSample(RuntimeFrameSample(ts, 100.0, 100.0)))
        }
        assertEquals(30, acc.currentWindowSampleCount)

        // 31st sample at 5,000 ms completes first window with 31 samples.
        val w1End = boundaryTs + MonotonicTime.msToNanos(5_000L)
        val w1 = acc.recordSample(RuntimeFrameSample(w1End, 100.0, 100.0))
        assertNotNull(w1)
        assertEquals(boundaryTs, w1!!.windowStartNanos)
        assertEquals(w1End, w1.windowEndNanos)
        assertEquals(31, w1.sampleCount)
        assertEquals(0, acc.currentWindowSampleCount)

        // Second window is non-overlapping, starting at w1End.
        for (i in 1..24) {
            val ts = w1End + MonotonicTime.msToNanos(250L * i)
            assertNull(acc.recordSample(RuntimeFrameSample(ts, 250.0, 250.0)))
        }
        val w2End = w1End + MonotonicTime.msToNanos(6_250L)
        val w2 = acc.recordSample(RuntimeFrameSample(w2End, 250.0, 250.0))
        assertNotNull(w2)
        assertEquals(w1End, w2!!.windowStartNanos)
        assertEquals(w2End, w2.windowEndNanos)
        assertEquals(25, w2.sampleCount)
    }

    @Test
    fun partialWindowIsDiscardedOnCloseSession() {
        val start = 20_000_000_000L
        val acc = RuntimeHealthAccumulator(FakeMonotonicClock(start))
        acc.startSession(start)
        val boundaryTs = completeWarmupWith15Frames(acc, start)

        for (i in 1..20) {
            assertNull(
                acc.recordSample(
                    RuntimeFrameSample(boundaryTs + MonotonicTime.msToNanos(200L * i), 200.0, 200.0),
                ),
            )
        }
        assertEquals(20, acc.currentWindowSampleCount)

        acc.closeSession()
        assertFalse(acc.isSessionActive)
        assertFalse(acc.isWarmupComplete)
        assertEquals(0, acc.currentWindowSampleCount)
        assertNull(
            acc.recordSample(
                RuntimeFrameSample(boundaryTs + MonotonicTime.msToNanos(5_000L), 200.0, 200.0),
            ),
        )
    }

    @Test
    fun vrrNormalizationDelayedThresholdAndInvalidSampleRejection() {
        val start = 50_000_000_000L
        val acc = RuntimeHealthAccumulator(FakeMonotonicClock(start))
        acc.startSession(start)
        val boundaryTs = completeWarmupWith15Frames(acc, start)

        // Feed invalid samples; none may advance count or emit a window.
        val invalidSamples = listOf(
            RuntimeFrameSample(boundaryTs + MonotonicTime.msToNanos(100L), 0.0, 16.67),
            RuntimeFrameSample(boundaryTs + MonotonicTime.msToNanos(100L), -5.0, 16.67),
            RuntimeFrameSample(boundaryTs + MonotonicTime.msToNanos(100L), 16.67, 0.0),
            RuntimeFrameSample(boundaryTs + MonotonicTime.msToNanos(100L), 16.67, -16.67),
            RuntimeFrameSample(boundaryTs + MonotonicTime.msToNanos(100L), Double.NaN, 16.67),
            RuntimeFrameSample(boundaryTs + MonotonicTime.msToNanos(100L), Double.POSITIVE_INFINITY, 16.67),
            RuntimeFrameSample(boundaryTs + MonotonicTime.msToNanos(100L), 16.67, Double.NaN),
            RuntimeFrameSample(boundaryTs + MonotonicTime.msToNanos(100L), Double.MAX_VALUE, Double.MIN_VALUE),
            RuntimeFrameSample(boundaryTs + MonotonicTime.msToNanos(100L), 16.67, 16.67, isValid = false),
            RuntimeFrameSample(boundaryTs + MonotonicTime.msToNanos(100L), 16.67, 16.67, isFallback = true),
            RuntimeFrameSample(boundaryTs + MonotonicTime.msToNanos(100L), 16.67, 16.67, isDisplayRefreshTransition = true),
            RuntimeFrameSample(boundaryTs - 1L, 16.67, 16.67), // backwards timestamp
        )
        for (bad in invalidSamples) {
            assertNull(acc.recordSample(bad))
        }
        assertEquals(0, acc.currentWindowSampleCount)

        // Mix 60Hz (16.6667ms) and 120Hz (8.3333ms) targets.
        // 24 samples at exact normalized = 1.0 + 1 sample at exact normalized = 1.5 (NOT delayed since > 1.5).
        var ts = boundaryTs
        for (i in 1..24) {
            ts += MonotonicTime.msToNanos(200L)
            val target = if (i % 2 == 0) 8.333333 else 16.666667
            assertNull(acc.recordSample(RuntimeFrameSample(ts, target, target)))
        }
        ts += MonotonicTime.msToNanos(200L)
        val w = acc.recordSample(RuntimeFrameSample(ts, 15.0, 10.0)) // normalized = 1.5 exactly
        assertNotNull(w)
        assertEquals(25, w!!.sampleCount)
        assertEquals(0, w.delayedCount)
        assertEquals(25.0 / 25.5, w.normalizedPerfRatio, 1e-9)
        assertEquals(0.0, w.delayedFraction, 1e-9)
        assertEquals(RuntimeHealthWindowClass.HEALTHY, w.classification)

        // Confirm normalized = 1.51 IS delayed, and refresh transition hook preserves state.
        for (i in 1..24) {
            ts += MonotonicTime.msToNanos(200L)
            if (i == 12) {
                acc.onDisplayRefreshTransition()
                assertNull(
                    acc.recordSample(
                        RuntimeFrameSample(ts, 50.0, 10.0, isDisplayRefreshTransition = true),
                    ),
                )
            }
            assertNull(acc.recordSample(RuntimeFrameSample(ts, 10.0, 10.0)))
        }
        assertEquals(24, acc.currentWindowSampleCount)
        ts += MonotonicTime.msToNanos(200L)
        val w2 = acc.recordSample(RuntimeFrameSample(ts, 15.1, 10.0)) // normalized = 1.51 > 1.5
        assertNotNull(w2)
        assertEquals(1, w2!!.delayedCount)
        assertEquals(1.0 / 25.0, w2.delayedFraction, 1e-9)
    }

    @Test
    fun classificationExactBoundaries() {
        assertEquals(RuntimeHealthWindowClass.DEGRADED, RuntimeHealthAccumulator.classify(0.7999, 0.0))
        assertEquals(RuntimeHealthWindowClass.NEUTRAL, RuntimeHealthAccumulator.classify(0.80, 0.0))
        assertEquals(RuntimeHealthWindowClass.DEGRADED, RuntimeHealthAccumulator.classify(1.0, 0.15))
        assertEquals(RuntimeHealthWindowClass.NEUTRAL, RuntimeHealthAccumulator.classify(1.0, 0.1499))

        assertEquals(RuntimeHealthWindowClass.HEALTHY, RuntimeHealthAccumulator.classify(0.92, 0.05))
        assertEquals(RuntimeHealthWindowClass.NEUTRAL, RuntimeHealthAccumulator.classify(0.9199, 0.05))
        assertEquals(RuntimeHealthWindowClass.NEUTRAL, RuntimeHealthAccumulator.classify(0.92, 0.0501))

        assertEquals(RuntimeHealthWindowClass.NEUTRAL, RuntimeHealthAccumulator.classify(Double.NaN, 0.0))
        assertEquals(RuntimeHealthWindowClass.NEUTRAL, RuntimeHealthAccumulator.classify(1.0, Double.POSITIVE_INFINITY))
    }

    private fun completeWarmupWith15Frames(acc: RuntimeHealthAccumulator, startNanos: Long): Long {
        for (i in 1..14) {
            val ts = startNanos + MonotonicTime.msToNanos(140L * i)
            assertNull(acc.recordSample(RuntimeFrameSample(ts, 140.0, 140.0)))
        }
        val boundaryTs = startNanos + MonotonicTime.msToNanos(2_000L)
        assertNull(acc.recordSample(RuntimeFrameSample(boundaryTs, 40.0, 40.0)))
        assertTrue(acc.isWarmupComplete)
        return boundaryTs
    }
}
