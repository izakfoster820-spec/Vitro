package com.izakfoster.vitro.signals

import com.izakfoster.vitro.core.Clock
import org.junit.Assert.assertEquals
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

        // Screen off + on + userPresent within 2 s of t=0 -> still ignored by dedupe window.
        clock.advanceMs(500L) // t = 1.0 s
        signal.screenOff()
        signal.screenOn(keyguardLocked = true)
        signal.userPresent()
        assertEquals(LockState.Locked, signal.currentState())
        assertEquals(0f to 0f, signal.sample())

        // After 2.0 s window elapses -> accepted.
        clock.advanceMs(1_000L) // t = 2.0 s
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
    fun keyguardLockedOnlyTransitionsOffOrUnlockedNotLockedToArmed() {
        val clock = FakeClock(0L)
        val signal = LockSignal(clock, LockState.Off)

        signal.keyguardLocked(true)
        assertEquals(LockState.Locked, signal.currentState())

        // Polling keyguardLocked(false) must NOT bypass userPresent() per §4.1.
        signal.keyguardLocked(false)
        assertEquals(LockState.Locked, signal.currentState())

        signal.screenOff()
        signal.keyguardLocked(false)
        assertEquals(LockState.Unlocked, signal.currentState())

        signal.keyguardLocked(true)
        assertEquals(LockState.Locked, signal.currentState())
    }
}
