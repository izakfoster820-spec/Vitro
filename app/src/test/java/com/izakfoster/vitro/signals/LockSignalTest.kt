package com.izakfoster.vitro.signals

import com.izakfoster.vitro.core.Clock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LockSignalTest {

    private class FakeClock(var nowNanos: Long = 0L) : Clock {
        override fun monotonicNanos(): Long = nowNanos
        override fun currentTimeMillis(): Long = nowNanos / 1_000_000L

        fun advanceMs(ms: Long) {
            nowNanos += ms * 1_000_000L
        }
    }

    @Test
    fun keyguardVisibleUnlockStartsPulseImmediatelyAndEasesLockState() {
        val clock = FakeClock(0L)
        val signal = LockSignal(clock, LockState.Off)

        signal.visible(true)
        signal.screenOn(keyguardLocked = true)
        assertEquals(LockState.Locked, signal.currentState())
        assertEquals(0f to 0f, signal.sample())

        signal.userPresent()
        assertEquals(LockState.Unlocking, signal.currentState())
        val start = signal.sample()
        assertEquals(0f, start.first, 1e-5f)
        assertEquals(0f, start.second, 1e-5f)

        clock.advanceMs(400L)
        val mid = signal.sample()
        assertEquals(0.5f, mid.first, 1e-4f)
        assertTrue(mid.second > 0f)

        clock.advanceMs(400L) // t = 0.8 s
        val settledLock = signal.sample()
        assertEquals(1f, settledLock.first, 1e-5f)
        assertTrue(settledLock.second > 0f)
    }

    @Test
    fun hiddenOnKeyguardArmsUntilFirstVisibleFrame() {
        val clock = FakeClock(5_000_000_000L)
        val signal = LockSignal(clock, LockState.Off)

        signal.visible(false)
        signal.screenOn(keyguardLocked = true)
        signal.userPresent()
        assertEquals(LockState.Armed, signal.currentState())
        assertEquals(0f to 0f, signal.sample())

        clock.advanceMs(1_000L)
        assertEquals(LockState.Armed, signal.currentState())
        assertEquals(0f to 0f, signal.sample())

        signal.visible(true)
        assertEquals(LockState.Unlocking, signal.currentState())
        // Pulse curve starts from t = 0 on the moment it became visible.
        assertEquals(0f to 0f, signal.sample())

        clock.advanceMs(300L)
        val peak = signal.sample()
        assertEquals(1f, peak.second, 1e-4f)
    }

    @Test
    fun armExpiresAfterThreeSecondsWithoutPulseAndSetsLockStateOne() {
        val clock = FakeClock(1_000_000_000L)
        val signal = LockSignal(clock, LockState.Off)

        signal.visible(false)
        signal.screenOn(keyguardLocked = true)
        signal.userPresent()
        assertEquals(LockState.Armed, signal.currentState())

        clock.advanceMs(2_999L)
        assertEquals(LockState.Armed, signal.currentState())

        clock.advanceMs(1L) // 3.0 s elapsed
        assertEquals(LockState.Unlocked, signal.currentState())
        assertEquals(1f to 0f, signal.sample())

        clock.advanceMs(7_000L) // go home 10 s later
        signal.visible(true)
        assertEquals(LockState.Unlocked, signal.currentState())
        assertEquals(1f to 0f, signal.sample())
    }

    @Test
    fun duplicateUserPresentWithinTwoSecondsIsIgnoredAndZeroClockAccepted() {
        val clock = FakeClock(0L)
        val signal = LockSignal(clock, LockState.Off)

        signal.visible(true)
        signal.screenOn(keyguardLocked = true)
        // First userPresent at t = 0 must be accepted despite 0L timestamp.
        signal.userPresent()
        assertEquals(LockState.Unlocking, signal.currentState())

        clock.advanceMs(500L)
        val beforeDup = signal.sample()
        signal.userPresent() // duplicate within 2 s while Unlocking
        assertEquals(LockState.Unlocking, signal.currentState())
        val afterDup = signal.sample()
        assertEquals(beforeDup.first, afterDup.first, 1e-6f)
        assertEquals(beforeDup.second, afterDup.second, 1e-6f)

        // Screen off + on + userPresent within 2 s of t=0 -> suppresses duplicate pulse
        // but snaps cleanly to Unlocked instead of deadlocking in Locked.
        clock.advanceMs(500L) // t = 1.0 s
        signal.screenOff()
        signal.screenOn(keyguardLocked = true)
        signal.userPresent()
        assertEquals(LockState.Unlocked, signal.currentState())
        assertEquals(1f to 0f, signal.sample())
        assertFalse(signal.needsUnlockPoll)

        // After 2.0 s window elapses -> lock/unlock triggers a fresh Unlocking pulse.
        clock.advanceMs(1_000L) // t = 2.0 s
        signal.screenOff()
        signal.screenOn(keyguardLocked = true)
        signal.userPresent()
        assertEquals(LockState.Unlocking, signal.currentState())
    }

    @Test
    fun screenOffMidPulseResetsToOffWithZeroValues() {
        val clock = FakeClock(0L)
        val signal = LockSignal(clock, LockState.Off)

        signal.visible(true)
        signal.screenOn(keyguardLocked = true)
        signal.userPresent()
        clock.advanceMs(300L)
        assertEquals(1f, signal.sample().second, 1e-4f)

        signal.screenOff()
        assertEquals(LockState.Off, signal.currentState())
        assertEquals(0f to 0f, signal.sample())
        assertTrue(signal.needsUnlockPoll)
    }

    @Test
    fun pulseCurvePeaksAtPointThreeAndReturnsToZeroAtOnePointFive() {
        val clock = FakeClock(0L)
        val signal = LockSignal(clock, LockState.Unlocked)
        assertEquals(1f to 0f, signal.sample())

        signal.simulateUnlock()
        assertEquals(LockState.Unlocking, signal.currentState())

        val out = FloatArray(2)
        clock.advanceMs(150L)
        signal.sampleAt(clock.monotonicNanos(), out)
        val p150 = out[1]
        assertTrue(p150 > 0f && p150 < 1f)

        clock.advanceMs(150L) // t = 0.30 s
        signal.sampleAt(clock.monotonicNanos(), out)
        val p300 = out[1]
        assertEquals(1f, p300, 1e-5f)

        // Dropped frame jump directly to t = 0.60 s yields exact pure-function curve value.
        clock.advanceMs(300L)
        signal.sampleAt(clock.monotonicNanos(), out)
        val p600 = out[1]
        assertTrue(p600 > 0f && p600 < p300)
        // At t = 0.60 s: smoothstep(0.3, 1.5, 0.6) = smoothstep(0.25) = 0.15625 -> pulse = 0.84375.
        assertEquals(0.84375f, p600, 1e-4f)

        clock.advanceMs(900L) // t = 1.50 s
        signal.sampleAt(clock.monotonicNanos(), out)
        assertEquals(1f, out[0], 1e-5f)
        assertEquals(0f, out[1], 1e-5f)
        assertEquals(LockState.Unlocked, signal.currentState())
    }

    @Test
    fun initUnlockedAndAppSwitchingStayUnlockedWithoutPulse() {
        val clock = FakeClock(1_000_000_000L)
        val signal = LockSignal(clock, LockState.Unlocked)
        assertFalse(signal.needsUnlockPoll)

        signal.visible(true)
        signal.keyguardLocked(false)
        assertEquals(LockState.Unlocked, signal.currentState())
        assertEquals(1f to 0f, signal.sample())

        // App switching (hidden then visible while still unlocked) must not pulse or sweep.
        clock.advanceMs(5_000L)
        signal.visible(false)
        clock.advanceMs(2_000L)
        signal.keyguardLocked(false)
        signal.visible(true)
        assertEquals(LockState.Unlocked, signal.currentState())
        assertEquals(1f to 0f, signal.sample())
        assertFalse(signal.needsUnlockPoll)
    }

    @Test
    fun screenOnWithoutKeyguardSnapsToUnlockedWithoutScreenOnSweep() {
        val clock = FakeClock(1_000_000_000L)
        val signal = LockSignal(clock, LockState.Off)
        signal.visible(true)

        signal.screenOn(keyguardLocked = false)
        assertEquals(LockState.Unlocked, signal.currentState())
        assertEquals(1f to 0f, signal.sample())
        assertFalse(signal.needsUnlockPoll)

        // Screen on WITH keyguard locked must stay Locked with zero pulse.
        signal.screenOff()
        assertEquals(LockState.Off, signal.currentState())
        signal.screenOn(keyguardLocked = true)
        assertEquals(LockState.Locked, signal.currentState())
        assertEquals(0f to 0f, signal.sample())
        assertTrue(signal.needsUnlockPoll)
    }

    @Test
    fun keyguardFlipFallbackTriggersSingleUnlockAndDeduplicatesBroadcast() {
        val clock = FakeClock(10_000_000_000L)
        val signal = LockSignal(clock, LockState.Off)

        signal.keyguardLocked(true)
        assertEquals(LockState.Locked, signal.currentState())
        assertTrue(signal.needsUnlockPoll)

        // Visible Lock Screen -> keyguardLocked(false) triggers smooth Unlocking even if
        // ACTION_USER_PRESENT was delayed or dropped by OEM (e.g. HyperOS).
        signal.visible(true)
        signal.keyguardLocked(false)
        assertEquals(LockState.Unlocking, signal.currentState())
        assertFalse(signal.needsUnlockPoll)

        clock.advanceMs(300L)
        val peak = signal.sample()
        assertEquals(1f, peak.second, 1e-4f)

        // Delayed ACTION_USER_PRESENT right after poll-triggered unlock must NOT restart or double-pulse.
        signal.userPresent()
        assertEquals(LockState.Unlocking, signal.currentState())
        val afterBroadcast = signal.sample()
        assertEquals(peak.first, afterBroadcast.first, 1e-6f)
        assertEquals(peak.second, afterBroadcast.second, 1e-6f)

        // Hidden Lock Screen -> keyguardLocked(false) arms until visible(true).
        clock.advanceMs(3_000L)
        signal.screenOff()
        signal.visible(false)
        signal.screenOn(keyguardLocked = true)
        assertEquals(LockState.Locked, signal.currentState())
        signal.keyguardLocked(false)
        assertEquals(LockState.Armed, signal.currentState())
        signal.visible(true)
        assertEquals(LockState.Unlocking, signal.currentState())

        // Off -> keyguardLocked(false) snaps cleanly to Unlocked with zero sweep.
        signal.screenOff()
        signal.keyguardLocked(false)
        assertEquals(LockState.Unlocked, signal.currentState())
        assertEquals(1f to 0f, signal.sample())
        assertFalse(signal.needsUnlockPoll)

        signal.keyguardLocked(true)
        assertEquals(LockState.Locked, signal.currentState())
        assertTrue(signal.needsUnlockPoll)
    }

    @Test
    fun userPresentFollowedByKeyguardFalsePollIsNoOp() {
        val clock = FakeClock(10_000_000_000L)
        val signal = LockSignal(clock, LockState.Locked)
        signal.visible(true)

        signal.userPresent()
        assertEquals(LockState.Unlocking, signal.currentState())
        clock.advanceMs(200L)
        val beforePoll = signal.sample()

        signal.keyguardLocked(false)
        val afterPoll = signal.sample()
        assertEquals(LockState.Unlocking, signal.currentState())
        assertEquals(beforePoll.first, afterPoll.first, 1e-6f)
        assertEquals(beforePoll.second, afterPoll.second, 1e-6f)
    }

    @Test
    fun screenOnTimeResetsOnScreenOnAndVisibilityAfterOffAndClampsAtCeiling() {
        val clock = FakeClock(1_000_000_000L)
        val signal = LockSignal(clock, LockState.Off)
        val out = FloatArray(3)

        signal.sampleAt(clock.monotonicNanos(), out)
        assertEquals(0f, out[2], 1e-6f)

        // Screen turns on while hidden -> waits to start counting until visible, starting at 0.0.
        signal.screenOn(keyguardLocked = true)
        clock.advanceMs(5_000L)
        signal.sampleAt(clock.monotonicNanos(), out)
        assertEquals(0f, out[2], 1e-6f)

        signal.visible(true)
        signal.sampleAt(clock.monotonicNanos(), out)
        assertEquals(0f, out[2], 1e-6f)

        clock.advanceMs(2_500L)
        signal.sampleAt(clock.monotonicNanos(), out)
        assertEquals(2.5f, out[2], 1e-4f)

        // Screen off resets to 0.0; returning to visibility after screen-off starts at 0.0.
        signal.screenOff()
        signal.sampleAt(clock.monotonicNanos(), out)
        assertEquals(0f, out[2], 1e-6f)

        signal.visible(false)
        clock.advanceMs(10_000L)
        signal.screenOn(keyguardLocked = false)
        signal.visible(true)
        signal.sampleAt(clock.monotonicNanos(), out)
        assertEquals(0f, out[2], 1e-6f)

        clock.advanceMs(1_500L)
        signal.sampleAt(clock.monotonicNanos(), out)
        assertEquals(1.5f, out[2], 1e-4f)

        // App switch (hidden then visible while screen stayed on) pauses without resetting.
        signal.visible(false)
        clock.advanceMs(8_000L)
        signal.visible(true)
        signal.sampleAt(clock.monotonicNanos(), out)
        assertEquals(1.5f, out[2], 1e-4f)

        clock.advanceMs(500L)
        signal.sampleAt(clock.monotonicNanos(), out)
        assertEquals(2.0f, out[2], 1e-4f)

        // ACTION_SCREEN_ON while already visible resets back to 0.0.
        signal.screenOn(keyguardLocked = true)
        signal.sampleAt(clock.monotonicNanos(), out)
        assertEquals(0f, out[2], 1e-6f)

        // Clamps strictly to 3600.0 ceiling.
        clock.advanceMs(4_000_000L)
        signal.sampleAt(clock.monotonicNanos(), out)
        assertEquals(LockSignal.MAX_SCREEN_ON_TIME_SEC, out[2], 1e-4f)

        // simulateWake resets uScreenOnTime to 0.0 without disturbing lock state or pulse.
        signal.simulateWake()
        signal.sampleAt(clock.monotonicNanos(), out)
        assertEquals(0f, out[2], 1e-6f)
        assertEquals(LockState.Locked, signal.currentState())
        assertEquals(0f, out[0], 1e-6f)
        assertEquals(0f, out[1], 1e-6f)
    }
}
