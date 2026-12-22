package com.izakfoster.vitro.signals

import com.izakfoster.vitro.core.Clock

enum class LockState {
    Off,
    Locked,
    Armed,
    Unlocking,
    Unlocked,
}

/**
 * Pure JVM unlock state machine implementing Blueprint §4.1.
 *
 * `uLockState` and `uUnlockPulse` are pure functions of `(state, enteredAtNanos, nowNanos)`
 * so dropped frames never stretch or stall either curve.
 */
class LockSignal(
    private val clock: Clock,
    initialState: LockState = LockState.Off,
) {
    private val lock = Any()

    private var state: LockState = initialState
    private var enteredAtNanos: Long = clock.monotonicNanos()
    private var isVisible: Boolean = false
    private var isKeyguardLocked: Boolean = (initialState == LockState.Locked)
    private var hasAcceptedUserPresent: Boolean = false
    private var lastAcceptedUserPresentNanos: Long = 0L

    fun currentState(): LockState = synchronized(lock) {
        advanceTimeLocked(clock.monotonicNanos())
        state
    }

    fun screenOn(keyguardLocked: Boolean = isKeyguardLocked) = synchronized(lock) {
        val now = clock.monotonicNanos()
        advanceTimeLocked(now)
        isKeyguardLocked = keyguardLocked
        if (state == LockState.Off) {
            if (keyguardLocked) {
                enterStateLocked(LockState.Locked, now)
            } else {
                enterArmedLocked(now)
            }
        }
    }

    fun screenOff() = synchronized(lock) {
        enterStateLocked(LockState.Off, clock.monotonicNanos())
    }

    fun userPresent() = synchronized(lock) {
        val now = clock.monotonicNanos()
        advanceTimeLocked(now)
        isKeyguardLocked = false
        if (hasAcceptedUserPresent && (now - lastAcceptedUserPresentNanos) < USER_PRESENT_DEDUPE_NANOS) {
            return@synchronized
        }
        if (state == LockState.Locked || state == LockState.Off) {
            hasAcceptedUserPresent = true
            lastAcceptedUserPresentNanos = now
            enterArmedLocked(now)
        }
    }

    fun visible(visible: Boolean) = synchronized(lock) {
        val now = clock.monotonicNanos()
        advanceTimeLocked(now)
        isVisible = visible
        if (visible && state == LockState.Armed) {
            enterStateLocked(LockState.Unlocking, now)
        }
    }

    /**
     * Updates keyguard lock state polled strictly at gate transitions (never per frame).
     */
    fun keyguardLocked(locked: Boolean) = synchronized(lock) {
        val now = clock.monotonicNanos()
        advanceTimeLocked(now)
        isKeyguardLocked = locked
        if (state == LockState.Off) {
            if (locked) {
                enterStateLocked(LockState.Locked, now)
            } else {
                enterStateLocked(LockState.Unlocked, now)
            }
        } else if (state == LockState.Unlocked && locked) {
            enterStateLocked(LockState.Locked, now)
        }
    }

    fun simulateUnlock() = synchronized(lock) {
        val now = clock.monotonicNanos()
        isVisible = true
        isKeyguardLocked = false
        enterStateLocked(LockState.Unlocking, now)
    }

    fun sample(): Pair<Float, Float> = synchronized(lock) {
        val now = clock.monotonicNanos()
        advanceTimeLocked(now)
        evaluateLocked(now)
    }

    /**
     * Allocation-free sampling helper writing `[uLockState, uUnlockPulse]` into [out].
     */
    fun sampleAt(nowNanos: Long, out: FloatArray) = synchronized(lock) {
        advanceTimeLocked(nowNanos)
        when (state) {
            LockState.Off, LockState.Locked, LockState.Armed -> {
                out[0] = 0f
                out[1] = 0f
            }
            LockState.Unlocked -> {
                out[0] = 1f
                out[1] = 0f
            }
            LockState.Unlocking -> {
                val tSec = ((nowNanos - enteredAtNanos).coerceAtLeast(0L) / NANOS_PER_SEC).toFloat()
                out[0] = smoothstep(0f, LOCK_STATE_EASE_SEC, tSec)
                out[1] = pulseValue(tSec)
            }
        }
    }

    private fun enterArmedLocked(nowNanos: Long) {
        if (isVisible) {
            enterStateLocked(LockState.Unlocking, nowNanos)
        } else {
            enterStateLocked(LockState.Armed, nowNanos)
        }
    }

    private fun enterStateLocked(next: LockState, nowNanos: Long) {
        state = next
        enteredAtNanos = nowNanos
    }

    private fun advanceTimeLocked(nowNanos: Long) {
        val elapsed = nowNanos - enteredAtNanos
        if (state == LockState.Armed && elapsed >= ARM_TIMEOUT_NANOS) {
            enterStateLocked(LockState.Unlocked, nowNanos)
        } else if (state == LockState.Unlocking && elapsed >= PULSE_DURATION_NANOS) {
            enterStateLocked(LockState.Unlocked, nowNanos)
        }
    }

    private fun evaluateLocked(nowNanos: Long): Pair<Float, Float> {
        return when (state) {
            LockState.Off, LockState.Locked, LockState.Armed -> 0f to 0f
            LockState.Unlocked -> 1f to 0f
            LockState.Unlocking -> {
                val tSec = ((nowNanos - enteredAtNanos).coerceAtLeast(0L) / NANOS_PER_SEC).toFloat()
                smoothstep(0f, LOCK_STATE_EASE_SEC, tSec) to pulseValue(tSec)
            }
        }
    }

    private fun pulseValue(tSec: Float): Float {
        if (tSec < 0f || tSec > PULSE_DURATION_SEC) return 0f
        return smoothstep(0f, PULSE_PEAK_SEC, tSec) * (1f - smoothstep(PULSE_PEAK_SEC, PULSE_DURATION_SEC, tSec))
    }

    private fun smoothstep(edge0: Float, edge1: Float, x: Float): Float {
        val u = ((x - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
        return u * u * (3f - 2f * u)
    }

    companion object {
        const val ARM_TIMEOUT_NANOS: Long = 3_000_000_000L
        const val USER_PRESENT_DEDUPE_NANOS: Long = 2_000_000_000L
        const val PULSE_DURATION_NANOS: Long = 1_500_000_000L
        const val LOCK_STATE_EASE_SEC: Float = 0.8f
        const val PULSE_PEAK_SEC: Float = 0.3f
        const val PULSE_DURATION_SEC: Float = 1.5f
        private const val NANOS_PER_SEC: Double = 1_000_000_000.0
    }
}
