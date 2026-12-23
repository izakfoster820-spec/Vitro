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
    private var screenOnElapsedSec: Float = 0f
    private var lastScreenOnSampleNanos: Long = Long.MIN_VALUE
    private var screenWasOff: Boolean = (initialState == LockState.Off)
    private var pendingWakeReset: Boolean = false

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
        screenOnElapsedSec = 0f
        screenWasOff = false
        if (isVisible) {
            lastScreenOnSampleNanos = now
            pendingWakeReset = false
        } else {
            lastScreenOnSampleNanos = Long.MIN_VALUE
            pendingWakeReset = true
        }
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
        screenWasOff = true
        pendingWakeReset = false
        screenOnElapsedSec = 0f
        lastScreenOnSampleNanos = Long.MIN_VALUE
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
        if (visible) {
            if (screenWasOff || pendingWakeReset) {
                screenOnElapsedSec = 0f
                screenWasOff = false
                pendingWakeReset = false
            }
            lastScreenOnSampleNanos = now
            isVisible = true
            if (state == LockState.Armed) {
                enterStateLocked(LockState.Unlocking, now)
            }
        } else {
            if (isVisible && state != LockState.Off) {
                advanceScreenOnTimeLocked(now)
            }
            lastScreenOnSampleNanos = Long.MIN_VALUE
            isVisible = false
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

    /**
     * Resets `uScreenOnTime` to `0.0` to preview lock-screen wake animations without
     * altering `uLockState` or `uUnlockPulse`.
     */
    fun simulateWake() = synchronized(lock) {
        val now = clock.monotonicNanos()
        isVisible = true
        screenWasOff = false
        pendingWakeReset = false
        screenOnElapsedSec = 0f
        lastScreenOnSampleNanos = now
    }

    fun sample(): Pair<Float, Float> = synchronized(lock) {
        val now = clock.monotonicNanos()
        advanceTimeLocked(now)
        evaluateLocked(now)
    }

    fun sampleScreenOnTime(nowNanos: Long = clock.monotonicNanos()): Float = synchronized(lock) {
        advanceTimeLocked(nowNanos)
        advanceScreenOnTimeLocked(nowNanos)
        if (state == LockState.Off) 0f else screenOnElapsedSec
    }

    /**
     * Allocation-free sampling helper writing `[uLockState, uUnlockPulse]` (and `uScreenOnTime`
     * at index `2` when `out.size >= 3`) into [out].
     */
    fun sampleAt(nowNanos: Long, out: FloatArray) = synchronized(lock) {
        advanceTimeLocked(nowNanos)
        advanceScreenOnTimeLocked(nowNanos)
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
        if (out.size >= 3) {
            out[2] = if (state == LockState.Off) 0f else screenOnElapsedSec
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

    private fun advanceScreenOnTimeLocked(nowNanos: Long) {
        if (state == LockState.Off) {
            screenOnElapsedSec = 0f
            lastScreenOnSampleNanos = Long.MIN_VALUE
            return
        }
        if (!isVisible) return
        if (lastScreenOnSampleNanos == Long.MIN_VALUE) {
            lastScreenOnSampleNanos = nowNanos
            return
        }
        val dtNanos = (nowNanos - lastScreenOnSampleNanos).coerceAtLeast(0L)
        lastScreenOnSampleNanos = nowNanos
        val next = screenOnElapsedSec + (dtNanos / NANOS_PER_SEC).toFloat()
        screenOnElapsedSec = next.coerceIn(0f, MAX_SCREEN_ON_TIME_SEC)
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
        const val MAX_SCREEN_ON_TIME_SEC: Float = 3_600f
        private const val NANOS_PER_SEC: Double = 1_000_000_000.0
    }
}
