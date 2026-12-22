package com.izakfoster.vitro.gl

import com.izakfoster.vitro.core.Clock
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FrameWatchdogTest {

    private class FakeClock(var nanos: Long = 0L) : Clock {
        override fun monotonicNanos(): Long = nanos
        override fun currentTimeMillis(): Long = nanos / 1_000_000L
        fun advanceMs(ms: Long) {
            nanos += ms * 1_000_000L
        }
    }

    @Test
    fun tripsAfter10SecondsBelow5FpsAtBatteryTier() {
        val clock = FakeClock(1_000_000_000L)
        val watchdog = FrameWatchdog(clock)
        watchdog.onGateOpened()

        var tripped = false
        // 4 FPS = 1 frame every 250 ms. After 9.75 s should not trip; at >= 10 s must trip.
        for (i in 1..39) {
            clock.advanceMs(250)
            tripped = watchdog.recordPresentedFrame(TierProfile.BATTERY)
            assertFalse("Should not trip before 10 s (step $i)", tripped)
        }
        // Frame 40 is at exactly 10.0 s (window 10 completes with 4 FPS)
        clock.advanceMs(250)
        tripped = watchdog.recordPresentedFrame(TierProfile.BATTERY)
        assertTrue("Must trip after 10 s sustained < 5 FPS at Battery tier", tripped)
    }

    @Test
    fun doesNotTripAtBalancedOrUltraTier() {
        val clock = FakeClock(1_000_000_000L)
        val watchdog = FrameWatchdog(clock)
        watchdog.onGateOpened()

        for (i in 1..60) {
            clock.advanceMs(500) // 2 FPS for 30 s
            assertFalse(watchdog.recordPresentedFrame(TierProfile.BALANCED))
            assertFalse(watchdog.recordPresentedFrame(TierProfile.ULTRA))
        }
    }

    @Test
    fun streakResetsWhenFpsRecoversAboveThreshold() {
        val clock = FakeClock(1_000_000_000L)
        val watchdog = FrameWatchdog(clock)
        watchdog.onGateOpened()

        // 8 s at 4 FPS
        repeat(32) {
            clock.advanceMs(250)
            assertFalse(watchdog.recordPresentedFrame(TierProfile.BATTERY))
        }
        // 1 s at 10 FPS (recovery)
        repeat(10) {
            clock.advanceMs(100)
            assertFalse(watchdog.recordPresentedFrame(TierProfile.BATTERY))
        }
        // Another 8 s at 4 FPS -> still < 10 s consecutive
        repeat(32) {
            clock.advanceMs(250)
            assertFalse(watchdog.recordPresentedFrame(TierProfile.BATTERY))
        }
    }

    @Test
    fun gateCloseAndReopenResetsWatchdogWindowAndStreak() {
        val clock = FakeClock(1_000_000_000L)
        val watchdog = FrameWatchdog(clock)
        watchdog.onGateOpened()

        // 8 s at 4 FPS
        repeat(32) {
            clock.advanceMs(250)
            assertFalse(watchdog.recordPresentedFrame(TierProfile.BATTERY))
        }

        // Invisible for 60 seconds
        watchdog.onGateClosed()
        clock.advanceMs(60_000)
        watchdog.onGateOpened()

        // Next 8 s at 4 FPS must not inherit pre-hide streak or count hidden time
        repeat(32) {
            clock.advanceMs(250)
            assertFalse(watchdog.recordPresentedFrame(TierProfile.BATTERY))
        }
    }
}
