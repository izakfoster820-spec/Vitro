package com.izakfoster.vitro.gl

import com.izakfoster.vitro.core.MonotonicClock
import com.izakfoster.vitro.core.MonotonicTime
import com.izakfoster.vitro.core.SystemClock

/**
 * Centralized experimental constants for RuntimeHealth warmup, windowing,
 * classification, degraded streak TTL, and thermal cooldown/verification.
 *
 * These are experimental tuning constants, not universal performance guarantees.
 */
object RuntimeHealthConstants {
    const val WARMUP_MIN_ELAPSED_MS: Long = 2_000L
    const val WARMUP_MIN_VALID_FRAMES: Int = 15
    const val WARMUP_MAX_ELAPSED_MS: Long = 3_000L
    const val WARMUP_FALLBACK_MIN_VALID_FRAMES: Int = 3

    const val WINDOW_MIN_ELAPSED_MS: Long = 5_000L
    const val WINDOW_MIN_VALID_SAMPLES: Int = 25

    const val DELAYED_NORMALIZED_INTERVAL_THRESHOLD: Double = 1.5

    const val DEGRADED_RATIO_THRESHOLD: Double = 0.80
    const val DEGRADED_DELAYED_THRESHOLD: Double = 0.15

    const val HEALTHY_RATIO_THRESHOLD: Double = 0.92
    const val HEALTHY_DELAYED_THRESHOLD: Double = 0.05

    const val DEGRADED_STREAK_REQUIRED: Int = 3
    const val DEGRADED_STREAK_TTL_MS: Long = 300_000L

    const val THERMAL_COOLDOWN_MS: Long = 60_000L
    const val THERMAL_VERIFY_REQUIRED_HEALTHY_WINDOWS: Int = 3
}

/**
 * Classification of a completed, valid RuntimeHealth measurement window.
 */
enum class RuntimeHealthWindowClass {
    HEALTHY,
    NEUTRAL,
    DEGRADED,
}

/**
 * Single frame interval sample fed into [RuntimeHealthAccumulator].
 *
 * Timestamps must come from a single monotonic time domain matching the accumulator's clock.
 */
data class RuntimeFrameSample(
    val timestampNanos: Long,
    val actualIntervalMs: Double,
    val targetIntervalMs: Double,
    val isValid: Boolean = true,
    val isFallback: Boolean = false,
    val isDisplayRefreshTransition: Boolean = false,
)

/**
 * Completed non-overlapping RuntimeHealth measurement window.
 */
data class RuntimeHealthWindow(
    val windowStartNanos: Long,
    val windowEndNanos: Long,
    val sampleCount: Int,
    val delayedCount: Int,
    val normalizedPerfRatio: Double,
    val delayedFraction: Double,
    val classification: RuntimeHealthWindowClass,
)

/**
 * Pure JVM accumulator for VRR-normalized RuntimeHealth warmup and non-overlapping windows.
 *
 * Boundary rule: the valid frame that completes warmup establishes the start timestamp of the
 * first measurement window and is NOT counted as a sample in that first window. The first window
 * begins accumulating with the next eligible valid frame.
 *
 * Partial windows are discarded on [closeSession]. Invalid, fallback, non-finite, non-positive,
 * backwards-timestamp, and display-refresh-transition samples are rejected without resetting
 * warmup or ongoing window accumulation.
 */
class RuntimeHealthAccumulator(
    private val clock: MonotonicClock = SystemClock,
) {
    var isSessionActive: Boolean = false
        private set

    var isWarmupComplete: Boolean = false
        private set

    var warmupValidFrames: Int = 0
        private set

    var currentWindowSampleCount: Int = 0
        private set

    private var warmupStartNanos: Long = 0L
    private var windowStartNanos: Long = 0L
    private var lastAcceptedNanos: Long = 0L
    private var hasAcceptedFrame: Boolean = false
    private var windowNormalizedIntervalSum: Double = 0.0
    private var windowDelayedCount: Int = 0

    fun startSession(nowNanos: Long = clock.monotonicNanos()) {
        isSessionActive = true
        isWarmupComplete = false
        warmupValidFrames = 0
        warmupStartNanos = nowNanos
        windowStartNanos = nowNanos
        lastAcceptedNanos = nowNanos
        hasAcceptedFrame = false
        resetWindowCounters()
    }

    fun closeSession() {
        isSessionActive = false
        isWarmupComplete = false
        warmupValidFrames = 0
        hasAcceptedFrame = false
        resetWindowCounters()
    }

    /**
     * Explicit notification hook for a physical display refresh-rate transition.
     *
     * Refresh transitions do not reset warmup or ongoing window accumulation; the individual
     * transition sample must be flagged with [RuntimeFrameSample.isDisplayRefreshTransition]
     * so it is discarded inside [recordSample].
     */
    fun onDisplayRefreshTransition() {
        // Intentionally preserves warmup and window state.
    }

    /**
     * Processes one frame sample, returning a completed [RuntimeHealthWindow] when both the
     * minimum elapsed duration and minimum valid sample count are met.
     */
    fun recordSample(sample: RuntimeFrameSample): RuntimeHealthWindow? {
        if (!isSessionActive) return null
        if (!sample.isValid || sample.isFallback || sample.isDisplayRefreshTransition) return null
        if (!sample.actualIntervalMs.isFinite() || sample.actualIntervalMs <= 0.0) return null
        if (!sample.targetIntervalMs.isFinite() || sample.targetIntervalMs <= 0.0) return null

        val normalizedInterval = sample.actualIntervalMs / sample.targetIntervalMs
        if (!normalizedInterval.isFinite() || normalizedInterval <= 0.0) return null

        if (MonotonicTime.isBefore(sample.timestampNanos, warmupStartNanos)) return null
        if (hasAcceptedFrame && MonotonicTime.isBefore(sample.timestampNanos, lastAcceptedNanos)) {
            return null
        }

        lastAcceptedNanos = sample.timestampNanos
        hasAcceptedFrame = true

        if (!isWarmupComplete) {
            warmupValidFrames++
            val elapsedNanos = MonotonicTime.elapsedNanos(warmupStartNanos, sample.timestampNanos)
            val normalWarmupDone =
                elapsedNanos >= MonotonicTime.msToNanos(RuntimeHealthConstants.WARMUP_MIN_ELAPSED_MS) &&
                    warmupValidFrames >= RuntimeHealthConstants.WARMUP_MIN_VALID_FRAMES
            val fallbackWarmupDone =
                elapsedNanos >= MonotonicTime.msToNanos(RuntimeHealthConstants.WARMUP_MAX_ELAPSED_MS) &&
                    warmupValidFrames >= RuntimeHealthConstants.WARMUP_FALLBACK_MIN_VALID_FRAMES

            if (normalWarmupDone || fallbackWarmupDone) {
                isWarmupComplete = true
                // Completing frame establishes window boundary only; do not count it as a sample.
                windowStartNanos = sample.timestampNanos
                resetWindowCounters()
            }
            return null
        }

        currentWindowSampleCount++
        windowNormalizedIntervalSum += normalizedInterval
        if (normalizedInterval > RuntimeHealthConstants.DELAYED_NORMALIZED_INTERVAL_THRESHOLD) {
            windowDelayedCount++
        }

        val windowElapsedNanos = MonotonicTime.elapsedNanos(windowStartNanos, sample.timestampNanos)
        if (windowElapsedNanos < MonotonicTime.msToNanos(RuntimeHealthConstants.WINDOW_MIN_ELAPSED_MS) ||
            currentWindowSampleCount < RuntimeHealthConstants.WINDOW_MIN_VALID_SAMPLES
        ) {
            return null
        }

        val sampleCount = currentWindowSampleCount
        val delayedCount = windowDelayedCount
        val normalizedPerfRatio = sampleCount.toDouble() / windowNormalizedIntervalSum
        val delayedFraction = delayedCount.toDouble() / sampleCount.toDouble()
        val classification = classify(normalizedPerfRatio, delayedFraction)
        val completed = RuntimeHealthWindow(
            windowStartNanos = windowStartNanos,
            windowEndNanos = sample.timestampNanos,
            sampleCount = sampleCount,
            delayedCount = delayedCount,
            normalizedPerfRatio = normalizedPerfRatio,
            delayedFraction = delayedFraction,
            classification = classification,
        )

        // Start next non-overlapping window at the completed window's end timestamp.
        windowStartNanos = sample.timestampNanos
        resetWindowCounters()
        return completed
    }

    private fun resetWindowCounters() {
        currentWindowSampleCount = 0
        windowNormalizedIntervalSum = 0.0
        windowDelayedCount = 0
    }

    companion object {
        fun classify(
            normalizedPerfRatio: Double,
            delayedFraction: Double,
        ): RuntimeHealthWindowClass {
            if (!normalizedPerfRatio.isFinite() || !delayedFraction.isFinite()) {
                return RuntimeHealthWindowClass.NEUTRAL
            }
            return when {
                normalizedPerfRatio < RuntimeHealthConstants.DEGRADED_RATIO_THRESHOLD ||
                    delayedFraction >= RuntimeHealthConstants.DEGRADED_DELAYED_THRESHOLD ->
                    RuntimeHealthWindowClass.DEGRADED
                normalizedPerfRatio >= RuntimeHealthConstants.HEALTHY_RATIO_THRESHOLD &&
                    delayedFraction <= RuntimeHealthConstants.HEALTHY_DELAYED_THRESHOLD ->
                    RuntimeHealthWindowClass.HEALTHY
                else -> RuntimeHealthWindowClass.NEUTRAL
            }
        }
    }
}
