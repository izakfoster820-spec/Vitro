package com.izakfoster.vitro.gl

import com.izakfoster.vitro.core.Clock
import com.izakfoster.vitro.core.SystemClock

/**
 * Monitors achieved presented FPS in 1-second windows (§3.8).
 * If FPS stays below 5 FPS for 10 consecutive seconds while at [TierProfile.BATTERY],
 * trips so the renderer falls back to Safe mode (`TOO_HEAVY`).
 */
class FrameWatchdog(
    private val clock: Clock = SystemClock,
) {
    private var gateOpen: Boolean = false
    private var windowStartNanos: Long = 0L
    private var framesInWindow: Int = 0
    private var lowFpsStreakNanos: Long = 0L

    var latestFps: Float = 0f
        private set

    fun onGateOpened() {
        gateOpen = true
        windowStartNanos = clock.monotonicNanos()
        framesInWindow = 0
        lowFpsStreakNanos = 0L
    }

    fun onGateClosed() {
        gateOpen = false
        windowStartNanos = 0L
        framesInWindow = 0
        lowFpsStreakNanos = 0L
    }

    fun reset() {
        windowStartNanos = if (gateOpen) clock.monotonicNanos() else 0L
        framesInWindow = 0
        lowFpsStreakNanos = 0L
        latestFps = 0f
    }

    /**
     * Records a presented frame and returns `true` if the sustained-low-FPS
     * threshold has been breached at [TierProfile.BATTERY].
     */
    fun recordPresentedFrame(effectiveTier: TierProfile): Boolean {
        if (!gateOpen) return false
        val now = clock.monotonicNanos()
        if (windowStartNanos == 0L) {
            windowStartNanos = now
        }
        framesInWindow++
        val elapsedNanos = now - windowStartNanos
        if (elapsedNanos < WINDOW_NANOS) {
            return false
        }

        val windowFps = (framesInWindow.toDouble() * 1_000_000_000.0 / elapsedNanos.toDouble()).toFloat()
        latestFps = windowFps
        windowStartNanos = now
        framesInWindow = 0

        if (effectiveTier == TierProfile.BATTERY && windowFps < LOW_FPS_THRESHOLD) {
            lowFpsStreakNanos += elapsedNanos
            return lowFpsStreakNanos >= SUSTAINED_LOW_NANOS
        } else {
            lowFpsStreakNanos = 0L
            return false
        }
    }

    companion object {
        const val LOW_FPS_THRESHOLD: Float = 5.0f
        const val WINDOW_NANOS: Long = 1_000_000_000L
        const val SUSTAINED_LOW_NANOS: Long = 10_000_000_000L
    }
}

/**
 * Tracks EGL context rebuild attempts over a sliding 60-second window (§3.7).
 * More than 3 rebuilds within 60 seconds forces Safe mode to prevent infinite GPU reset loops.
 */
internal class ContextRecoveryTracker(
    private val clock: Clock = SystemClock,
) {
    private val rebuildTimestamps = ArrayDeque<Long>()

    /**
     * Records a rebuild attempt and returns `true` if full package recovery is still
     * within budget (`<= 3` rebuilds in the last 60 s), or `false` if exceeded.
     */
    fun recordRebuildAndShouldRetry(): Boolean {
        val now = clock.monotonicNanos()
        val cutoff = now - WINDOW_NANOS
        while (rebuildTimestamps.isNotEmpty() && rebuildTimestamps.first() < cutoff) {
            rebuildTimestamps.removeFirst()
        }
        rebuildTimestamps.addLast(now)
        return rebuildTimestamps.size <= MAX_REBUILDS_IN_WINDOW
    }

    fun reset() {
        rebuildTimestamps.clear()
    }

    companion object {
        const val MAX_REBUILDS_IN_WINDOW: Int = 3
        const val WINDOW_NANOS: Long = 60_000_000_000L
    }
}
