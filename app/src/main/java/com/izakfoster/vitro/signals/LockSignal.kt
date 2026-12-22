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
    private var isKeyguardLocked: Boolean = (initialState == LockState.Locked || initialState == LockState.Off)
    private var hasAcceptedUserPresent: Boolean = false
    private var lastAcceptedUserPresentNanos: Long = 0L

    /** True while the engine may need to poll KeyguardManager to detect a missed unlock broadcast. */
    @Volatile
    var needsUnlockPoll: Boolean = (initialState == LockState.Locked || initialState == LockState.Off)
        private set

    fun currentState(): LockState = synchronized(lock) {
        advanceTimeLocked(clock.monotonicNanos())
        state
    }

    fun screenOn(keyguardLocked: Boolean = isKeyguardLocked) = synchronized(lock) {
        val now = clock.monotonicNanos()
        advanceTimeLocked(now)
        isKeyguardLocked = keyguardLocked
        if (keyguardLocked) {
            enterStateLocked(LockState.Locked, now)
        } else if (state == LockState.Locked) {
            triggerUnlockTransitionLocked(now)
        } else if (state == LockState.Off) {
            enterStateLocked(LockState.Unlocked, now)
        }
    }

    fun screenOff() = synchronized(lock) {
        isKeyguardLocked = true
        enterStateLocked(LockState.Off, clock.monotonicNanos())
    }

    fun userPresent() = synchronized(lock) {
        val now = clock.monotonicNanos()
        advanceTimeLocked(now)
        isKeyguardLocked = false
        if (state == LockState.Locked || state == LockState.Off) {
            triggerUnlockTransitionLocked(now)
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
     * Updates keyguard lock state polled at gate transitions or via throttled visible-while-locked
     * fallback (for OEMs like HyperOS that delay or drop `ACTION_USER_PRESENT`).
     */
    fun keyguardLocked(locked: Boolean) = synchronized(lock) {
        val now = clock.monotonicNanos()
        advanceTimeLocked(now)
        isKeyguardLocked = locked
        if (locked) {
            if (state != LockState.Locked) {
                enterStateLocked(LockState.Locked, now)
            }
        } else if (state == LockState.Off) {
            enterStateLocked(LockState.Unlocked, now)
        } else if (state == LockState.Locked) {
            triggerUnlockTransitionLocked(now)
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

    private fun triggerUnlockTransitionLocked(nowNanos: Long) {
        if (hasAcceptedUserPresent && (nowNanos - lastAcceptedUserPresentNanos) < USER_PRESENT_DEDUPE_NANOS) {
            enterStateLocked(LockState.Unlocked, nowNanos)
            return
        }
        hasAcceptedUserPresent = true
        lastAcceptedUserPresentNanos = nowNanos
        enterArmedLocked(nowNanos)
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
        needsUnlockPoll = (next == LockState.Locked || next == LockState.Off)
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
