package com.izakfoster.vitro.gl

import kotlin.math.ceil

/**
 * Measurement phase for sustained CPU/pacing statistics.
 *
 * - [INSUFFICIENT_DATA]: No valid frames yet, or warm-up completed with fewer than
 *   `minSustainedSamples` sustained frames collected.
 * - [WARMING_UP]: Valid frames are being recorded, excluding the initial warm-up window
 *   (default 60 frames) from sustained percentiles.
 * - [SUSTAINED_MEASUREMENT]: Warm-up complete and enough valid sustained samples exist
 *   to compute rolling nearest-rank percentiles.
 */
enum class MeasurementPhase(val label: String) {
    INSUFFICIENT_DATA("Insufficient data"),
    WARMING_UP("Warming up"),
    SUSTAINED_MEASUREMENT("Sustained"),
}

data class PercentileTriplet(
    val p50: Double?,
    val p95: Double?,
    val p99: Double?,
)

/**
 * Fixed-capacity rolling window computing nearest-rank percentiles (`rank = ceil(p * N)`, 1-based).
 *
 * Uses preallocated primitive arrays so steady-state updates allocate zero objects on the render thread.
 */
class RollingPercentileWindow(
    val capacity: Int = DEFAULT_WINDOW_SIZE,
) {
    init {
        require(capacity > 0) { "RollingPercentileWindow capacity must be > 0, got $capacity" }
    }

    private val ring = DoubleArray(capacity)
    private val scratch = DoubleArray(capacity)
    private var writeIndex: Int = 0

    var count: Int = 0
        private set

    fun add(value: Double): Boolean {
        if (!value.isFinite() || value < 0.0) return false
        ring[writeIndex] = value
        writeIndex = (writeIndex + 1) % capacity
        if (count < capacity) {
            count++
        }
        return true
    }

    fun clear() {
        writeIndex = 0
        count = 0
    }

    fun percentile(p: Double): Double? {
        require(p > 0.0 && p <= 1.0) { "Percentile must be in (0, 1], got $p" }
        val n = count
        if (n == 0) return null
        copyAndSort(n)
        return nearestRankFromSorted(scratch, n, p)
    }

    fun snapshotPercentiles(): PercentileTriplet {
        val n = count
        if (n == 0) return PercentileTriplet(p50 = null, p95 = null, p99 = null)
        copyAndSort(n)
        return PercentileTriplet(
            p50 = nearestRankFromSorted(scratch, n, 0.50),
            p95 = nearestRankFromSorted(scratch, n, 0.95),
            p99 = nearestRankFromSorted(scratch, n, 0.99),
        )
    }

    fun countGreaterThan(threshold: Double): Int {
        if (!threshold.isFinite()) return 0
        val n = count
        var exceeded = 0
        for (i in 0 until n) {
            if (ring[i] > threshold) {
                exceeded++
            }
        }
        return exceeded
    }

    private fun copyAndSort(n: Int) {
        for (i in 0 until n) {
            scratch[i] = ring[i]
        }
        scratch.sort(0, n)
    }

    companion object {
        const val DEFAULT_WINDOW_SIZE: Int = 300

        /**
         * Nearest-rank percentile selection (`rank = ceil(percentile * N)` with 1-based indexing)
         * over a pre-sorted slice `sorted[0 until count]`.
         */
        fun nearestRankFromSorted(sorted: DoubleArray, count: Int, percentile: Double): Double {
            require(count > 0) { "count must be > 0" }
            val rankOneBased = ceil(percentile * count.toDouble()).toInt().coerceIn(1, count)
            return sorted[rankOneBased - 1]
        }
    }
}

data class CpuFrameStatsSnapshot(
    val phase: MeasurementPhase = MeasurementPhase.INSUFFICIENT_DATA,
    val warmupCompleted: Int = 0,
    val warmupTarget: Int = CpuFrameStatsTracker.DEFAULT_WARMUP_FRAMES,
    val windowCapacity: Int = RollingPercentileWindow.DEFAULT_WINDOW_SIZE,
    val sustainedSampleCount: Int = 0,
    val minSustainedSamples: Int = CpuFrameStatsTracker.DEFAULT_MIN_SUSTAINED_SAMPLES,
    val p50Ms: Double? = null,
    val p95Ms: Double? = null,
    val p99Ms: Double? = null,
    val emaFrameAndSwapMs: Double? = null,
    val invalidFrameCount: Long = 0L,
    val elapsedSustainedMs: Double? = null,
)

/**
 * Tracks CPU-side rendering work time separately from `eglSwapBuffers()` blocking and GPU execution.
 *
 * Excludes the first [warmupTarget] valid frames from sustained percentile statistics, then
 * maintains a rolling window of the most recent [windowCapacity] valid sustained frames.
 * Explicitly retains EMA only as [CpuFrameStatsSnapshot.emaFrameAndSwapMs] and never exposes
 * EMA as a percentile.
 */
class CpuFrameStatsTracker(
    val warmupTarget: Int = DEFAULT_WARMUP_FRAMES,
    val windowCapacity: Int = RollingPercentileWindow.DEFAULT_WINDOW_SIZE,
    val minSustainedSamples: Int = DEFAULT_MIN_SUSTAINED_SAMPLES,
) {
    init {
        require(warmupTarget >= 0) { "warmupTarget must be >= 0" }
        require(windowCapacity > 0) { "windowCapacity must be > 0" }
        require(minSustainedSamples in 1..windowCapacity) {
            "minSustainedSamples must be in 1..$windowCapacity, got $minSustainedSamples"
        }
    }

    private val sustainedWindow = RollingPercentileWindow(windowCapacity)
    private var warmupCompleted: Int = 0
    private var invalidFrameCount: Long = 0L
    private var emaFrameAndSwapMs: Double? = null
    private var sustainedStartNanos: Long? = null
    private var lastSustainedNanos: Long? = null

    val isWarmupComplete: Boolean
        get() = warmupCompleted >= warmupTarget

    /**
     * Records a completed, valid render-loop frame.
     *
     * @param cpuWorkNanos CPU-side frame work time (input sampling + GL command submission),
     *   measured strictly before `eglSwapBuffers()`.
     * @param totalFrameNanos Total render-thread time including `eglSwapBuffers()`, used only
     *   for the explicitly labeled EMA metric.
     * @param frameTimestampNanos Monotonic frame timestamp used to compute elapsed sustained duration.
     * @return `true` if the frame was valid and accepted, `false` if rejected as invalid.
     */
    fun recordValidFrame(
        cpuWorkNanos: Long,
        totalFrameNanos: Long,
        frameTimestampNanos: Long,
    ): Boolean {
        if (cpuWorkNanos < 0L || totalFrameNanos < 0L) {
            invalidFrameCount++
            return false
        }
        val cpuWorkMs = cpuWorkNanos / NANOS_PER_MS
        val totalMs = totalFrameNanos / NANOS_PER_MS
        if (!cpuWorkMs.isFinite() || !totalMs.isFinite()) {
            invalidFrameCount++
            return false
        }

        val prevEma = emaFrameAndSwapMs
        emaFrameAndSwapMs = if (prevEma == null) {
            totalMs
        } else {
            prevEma * EMA_PREV_WEIGHT + totalMs * EMA_CURRENT_WEIGHT
        }

        if (warmupCompleted < warmupTarget) {
            warmupCompleted++
            return true
        }

        sustainedWindow.add(cpuWorkMs)
        if (frameTimestampNanos > 0L) {
            val start = sustainedStartNanos
            if (start == null) {
                sustainedStartNanos = frameTimestampNanos
                lastSustainedNanos = frameTimestampNanos
            } else if (frameTimestampNanos >= start) {
                lastSustainedNanos = frameTimestampNanos
            }
        }
        return true
    }

    /**
     * Records an excluded/invalid frame (e.g. swap failure, surface/context loss, safe-mode fallback,
     * paused/non-vsync frame, or synchronous `glReadPixels` color-sampling frame).
     */
    fun recordInvalidFrame() {
        invalidFrameCount++
    }

    fun reset(clearInvalidCount: Boolean = true) {
        sustainedWindow.clear()
        warmupCompleted = 0
        emaFrameAndSwapMs = null
        sustainedStartNanos = null
        lastSustainedNanos = null
        if (clearInvalidCount) {
            invalidFrameCount = 0L
        }
    }

    fun snapshot(): CpuFrameStatsSnapshot {
        val sampleCount = sustainedWindow.count
        val phase = when {
            warmupCompleted == 0 && warmupTarget > 0 -> MeasurementPhase.INSUFFICIENT_DATA
            warmupCompleted < warmupTarget -> MeasurementPhase.WARMING_UP
            sampleCount < minSustainedSamples -> MeasurementPhase.INSUFFICIENT_DATA
            else -> MeasurementPhase.SUSTAINED_MEASUREMENT
        }

        val percentiles = if (phase == MeasurementPhase.SUSTAINED_MEASUREMENT) {
            sustainedWindow.snapshotPercentiles()
        } else {
            PercentileTriplet(p50 = null, p95 = null, p99 = null)
        }

        val startNanos = sustainedStartNanos
        val endNanos = lastSustainedNanos
        val elapsedMs = if (startNanos != null && endNanos != null && endNanos >= startNanos) {
            (endNanos - startNanos) / NANOS_PER_MS
        } else {
            null
        }

        return CpuFrameStatsSnapshot(
            phase = phase,
            warmupCompleted = warmupCompleted,
            warmupTarget = warmupTarget,
            windowCapacity = windowCapacity,
            sustainedSampleCount = sampleCount,
            minSustainedSamples = minSustainedSamples,
            p50Ms = percentiles.p50,
            p95Ms = percentiles.p95,
            p99Ms = percentiles.p99,
            emaFrameAndSwapMs = emaFrameAndSwapMs,
            invalidFrameCount = invalidFrameCount,
            elapsedSustainedMs = elapsedMs,
        )
    }

    companion object {
        const val DEFAULT_WARMUP_FRAMES: Int = 60
        const val DEFAULT_MIN_SUSTAINED_SAMPLES: Int = 20
        private const val NANOS_PER_MS: Double = 1_000_000.0
        private const val EMA_PREV_WEIGHT: Double = 0.8
        private const val EMA_CURRENT_WEIGHT: Double = 0.2
    }
}

/**
 * Distinguishes genuine hardware display presentation timestamps from render-loop/swap proxies.
 */
enum class PacingMeasurementSource(val label: String) {
    ACTUAL_PRESENTATION_TIMESTAMP("Actual presentation"),
    RENDER_LOOP_SWAP_PROXY("Proxy (render-loop/swap)"),
}

data class FramePacingSnapshot(
    val source: PacingMeasurementSource = PacingMeasurementSource.RENDER_LOOP_SWAP_PROXY,
    val sourceLimitationNote: String = FramePacingTracker.DEFAULT_PROXY_LIMITATION_NOTE,
    val actualPresentationSupported: Boolean = false,
    val actualIntervalP50Ms: Double? = null,
    val actualIntervalP95Ms: Double? = null,
    val proxyIntervalP50Ms: Double? = null,
    val proxyIntervalP95Ms: Double? = null,
    val swapDurationP50Ms: Double? = null,
    val swapDurationP95Ms: Double? = null,
    val displayRefreshRateHz: Double = FramePacingTracker.DEFAULT_DISPLAY_HZ,
    val displayRefreshRateFallback: Boolean = true,
    val targetFps: Double = 60.0,
    val targetIntervalMs: Double = 1000.0 / 60.0,
    val intervalSampleCount: Int = 0,
    val swapSampleCount: Int = 0,
    val delayedFrameEstimateCount: Int = 0,
    val delayedFrameEstimatePercent: Double? = null,
    val delayedFrameThresholdMultiplier: Double = FramePacingTracker.DEFAULT_DELAYED_THRESHOLD_MULTIPLIER,
    val invalidTimestampCount: Long = 0L,
)

/**
 * Tracks render-loop frame-to-frame intervals and CPU `eglSwapBuffers()` duration.
 *
 * Android's Java EGL14/EGLExt API does not expose `EGL_ANDROID_get_frame_timestamps`
 * (native NDK only), and `Window.OnFrameMetricsAvailableListener` does not observe
 * `SurfaceView`/`WallpaperService` EGL surfaces. All intervals tracked here are therefore
 * explicitly marked as [PacingMeasurementSource.RENDER_LOOP_SWAP_PROXY], and delayed-frame
 * counts are explicitly labeled estimates rather than physically dropped frames.
 */
class FramePacingTracker(
    val windowCapacity: Int = RollingPercentileWindow.DEFAULT_WINDOW_SIZE,
    val delayedThresholdMultiplier: Double = DEFAULT_DELAYED_THRESHOLD_MULTIPLIER,
) {
    init {
        require(windowCapacity > 0) { "windowCapacity must be > 0" }
        require(delayedThresholdMultiplier.isFinite() && delayedThresholdMultiplier > 1.0) {
            "delayedThresholdMultiplier must be finite and > 1.0"
        }
    }

    private val intervalWindow = RollingPercentileWindow(windowCapacity)
    private val swapDurationWindow = RollingPercentileWindow(windowCapacity)

    private var lastFrameTimestampNanos: Long? = null
    private var displayRefreshRateHz: Double = DEFAULT_DISPLAY_HZ
    private var displayRefreshRateFallback: Boolean = true
    private var targetFps: Double = DEFAULT_TARGET_FPS
    private var invalidTimestampCount: Long = 0L

    fun setDisplayRefreshRate(hz: Double, isFallback: Boolean) {
        if (hz.isFinite() && hz > 0.0) {
            displayRefreshRateHz = hz
            displayRefreshRateFallback = isFallback
        }
    }

    /**
     * Updates the effective target FPS. When the target changes meaningfully, clears historical
     * pacing/swap windows and breaks timestamp anchor continuity so old intervals are never
     * retroactively scored against the new target or converted into a transition delay spike.
     *
     * @return `true` if the target changed and historical windows were reset.
     */
    fun setTargetFps(fps: Double): Boolean {
        if (!fps.isFinite() || fps <= 0.0) return false
        if (kotlin.math.abs(fps - targetFps) > TARGET_FPS_EPSILON) {
            targetFps = fps
            intervalWindow.clear()
            swapDurationWindow.clear()
            lastFrameTimestampNanos = null
            return true
        }
        targetFps = fps
        return false
    }

    /**
     * Marks a continuity boundary (e.g., pause/resume, surface detach, context loss) so the
     * gap across non-rendering time is never recorded as a frame interval.
     */
    fun onDiscontinuity() {
        lastFrameTimestampNanos = null
    }

    /**
     * Records a completed render-loop swap timestamp and optional `eglSwapBuffers()` CPU duration.
     *
     * @param timestampNanos Monotonic completion timestamp of `renderAndSwap()`.
     * @param swapDurationNanos Optional CPU time spent inside `eglSwapBuffers()`.
     * @param includeInSustainedWindow When `false` (during warm-up), advances the timestamp
     *   anchor without adding samples to the sustained rolling windows.
     * @return `true` if the timestamp was valid, `false` if rejected.
     */
    fun recordPresentedFrame(
        timestampNanos: Long,
        swapDurationNanos: Long?,
        includeInSustainedWindow: Boolean = true,
    ): Boolean {
        if (timestampNanos <= 0L) {
            invalidTimestampCount++
            return false
        }

        val prev = lastFrameTimestampNanos
        if (prev != null) {
            val deltaNanos = timestampNanos - prev
            if (deltaNanos <= 0L) {
                invalidTimestampCount++
                return false
            }
            if (includeInSustainedWindow) {
                intervalWindow.add(deltaNanos / NANOS_PER_MS)
            }
        }
        lastFrameTimestampNanos = timestampNanos

        if (swapDurationNanos != null) {
            if (swapDurationNanos < 0L) {
                invalidTimestampCount++
            } else if (includeInSustainedWindow) {
                swapDurationWindow.add(swapDurationNanos / NANOS_PER_MS)
            }
        }
        return true
    }

    fun reset(clearInvalidCount: Boolean = true) {
        intervalWindow.clear()
        swapDurationWindow.clear()
        lastFrameTimestampNanos = null
        if (clearInvalidCount) {
            invalidTimestampCount = 0L
        }
    }

    fun snapshot(isSustainedReady: Boolean = true): FramePacingSnapshot {
        val expectedIntervalMs = targetIntervalMs(targetFps)
        val intervalCount = intervalWindow.count
        val swapCount = swapDurationWindow.count

        val intervalPercentiles = if (isSustainedReady && intervalCount > 0) {
            intervalWindow.snapshotPercentiles()
        } else {
            PercentileTriplet(p50 = null, p95 = null, p99 = null)
        }

        val swapPercentiles = if (isSustainedReady && swapCount > 0) {
            swapDurationWindow.snapshotPercentiles()
        } else {
            PercentileTriplet(p50 = null, p95 = null, p99 = null)
        }

        val delayedThresholdMs = expectedIntervalMs * delayedThresholdMultiplier
        val delayedCount = if (isSustainedReady && intervalCount > 0) {
            intervalWindow.countGreaterThan(delayedThresholdMs)
        } else {
            0
        }
        val delayedPct = if (isSustainedReady && intervalCount > 0) {
            (delayedCount.toDouble() * 100.0) / intervalCount.toDouble()
        } else {
            null
        }

        return FramePacingSnapshot(
            source = PacingMeasurementSource.RENDER_LOOP_SWAP_PROXY,
            sourceLimitationNote = DEFAULT_PROXY_LIMITATION_NOTE,
            actualPresentationSupported = false,
            actualIntervalP50Ms = null,
            actualIntervalP95Ms = null,
            proxyIntervalP50Ms = intervalPercentiles.p50,
            proxyIntervalP95Ms = intervalPercentiles.p95,
            swapDurationP50Ms = swapPercentiles.p50,
            swapDurationP95Ms = swapPercentiles.p95,
            displayRefreshRateHz = displayRefreshRateHz,
            displayRefreshRateFallback = displayRefreshRateFallback,
            targetFps = targetFps,
            targetIntervalMs = expectedIntervalMs,
            intervalSampleCount = intervalCount,
            swapSampleCount = swapCount,
            delayedFrameEstimateCount = delayedCount,
            delayedFrameEstimatePercent = delayedPct,
            delayedFrameThresholdMultiplier = delayedThresholdMultiplier,
            invalidTimestampCount = invalidTimestampCount,
        )
    }

    companion object {
        const val DEFAULT_DISPLAY_HZ: Double = 60.0
        const val DEFAULT_TARGET_FPS: Double = 60.0
        const val DEFAULT_DELAYED_THRESHOLD_MULTIPLIER: Double = 1.5
        const val DEFAULT_PROXY_LIMITATION_NOTE: String =
            "Render-loop/swap completion proxy; Android Java EGL14 does not expose EGL_ANDROID_get_frame_timestamps."
        private const val TARGET_FPS_EPSILON: Double = 1e-3
        private const val NANOS_PER_MS: Double = 1_000_000.0

        fun targetIntervalMs(targetFps: Double): Double {
            val safeFps = if (targetFps.isFinite() && targetFps > 0.0) targetFps else DEFAULT_TARGET_FPS
            return 1000.0 / safeFps
        }
    }
}

/**
 * Pure-JVM session coordinator for physical display refresh rate, tier divisor pacing, and
 * measurement-context reset boundaries.
 *
 * Physical display refresh rate is updated strictly from platform display metadata (or the
 * documented 60 Hz fallback when unavailable) and is NEVER derived from Choreographer callback
 * deltas, ensuring missed vsyncs under GPU/CPU overload cannot silently lower the target FPS.
 */
internal class RenderInstrumentationSession(
    val cpuTracker: CpuFrameStatsTracker = CpuFrameStatsTracker(),
    val pacingTracker: FramePacingTracker = FramePacingTracker(),
    private val onResetGpuStats: () -> Unit = {},
) {
    var physicalDisplayHz: Float = FALLBACK_DISPLAY_HZ
        private set

    var isDisplayHzFallback: Boolean = true
        private set

    var vsyncPeriodNanos: Long = nanosForRate(FALLBACK_DISPLAY_HZ)
        private set

    var activeTier: TierProfile? = TierProfile.BALANCED
        private set

    var fpsCap: Int = TierProfile.BALANCED.fpsCap
        private set

    var effectiveTargetFps: Float = TierProfile.effectiveFps(FALLBACK_DISPLAY_HZ, fpsCap)
        private set

    var targetIntervalNanos: Long = nanosForRate(effectiveTargetFps)
        private set

    private var lastPresentNanos: Long = 0L
    private var attachedSurfaceToken: Int = 0
    private var surfaceWidth: Int = 0
    private var surfaceHeight: Int = 0
    private var activeBloomEnabled: Boolean? = null

    init {
        pacingTracker.setDisplayRefreshRate(physicalDisplayHz.toDouble(), isDisplayHzFallback)
        pacingTracker.setTargetFps(effectiveTargetFps.toDouble())
    }

    /**
     * Applies a physical display refresh rate reported by Android's `Display`/`DisplayManager`.
     * Null or out-of-range values fall back to [FALLBACK_DISPLAY_HZ] with [isDisplayHzFallback]
     * set to `true`.
     *
     * @return `true` if physical display Hz, fallback status, or effective target FPS changed.
     */
    fun updatePhysicalDisplayHz(reportedHz: Float?): Boolean {
        val valid = reportedHz != null &&
            reportedHz.isFinite() &&
            reportedHz in MIN_VALID_DISPLAY_HZ..MAX_VALID_DISPLAY_HZ
        val nextHz = if (valid) reportedHz else FALLBACK_DISPLAY_HZ
        val nextFallback = !valid

        val hzChanged = kotlin.math.abs(nextHz - physicalDisplayHz) > DISPLAY_HZ_EPSILON ||
            nextFallback != isDisplayHzFallback
        physicalDisplayHz = nextHz
        isDisplayHzFallback = nextFallback
        vsyncPeriodNanos = nanosForRate(nextHz)
        pacingTracker.setDisplayRefreshRate(nextHz.toDouble(), nextFallback)

        val nextTarget = TierProfile.effectiveFps(physicalDisplayHz, fpsCap)
        targetIntervalNanos = nanosForRate(nextTarget)
        val targetChanged = pacingTracker.setTargetFps(nextTarget.toDouble())
        effectiveTargetFps = nextTarget
        if (targetChanged) {
            cpuTracker.reset()
            onResetGpuStats()
            lastPresentNanos = 0L
        }
        return hzChanged || targetChanged
    }

    fun setFpsCap(cap: Int): Boolean {
        val safeCap = cap.coerceAtLeast(1)
        if (safeCap == fpsCap) return false
        activeTier = null
        fpsCap = safeCap
        effectiveTargetFps = TierProfile.effectiveFps(physicalDisplayHz, fpsCap)
        targetIntervalNanos = nanosForRate(effectiveTargetFps)
        resetStats()
        return true
    }

    fun setTier(tier: TierProfile): Boolean {
        val tierChanged = tier != activeTier
        val capChanged = tier.fpsCap != fpsCap
        if (!tierChanged && !capChanged) return false
        activeTier = tier
        fpsCap = tier.fpsCap
        effectiveTargetFps = TierProfile.effectiveFps(physicalDisplayHz, fpsCap)
        targetIntervalNanos = nanosForRate(effectiveTargetFps)
        resetStats()
        return true
    }

    /**
     * Pure divisor cadence check against the physical vsync period and target interval.
     * Deliberately read-only with respect to [physicalDisplayHz] and [effectiveTargetFps].
     */
    fun shouldDrawOnVsync(frameTimeNanos: Long): Boolean {
        return lastPresentNanos == 0L ||
            (frameTimeNanos - lastPresentNanos) >= (targetIntervalNanos - vsyncPeriodNanos / 2L)
    }

    fun markVsyncPresented(frameTimeNanos: Long) {
        lastPresentNanos = frameTimeNanos
    }

    fun resetPresentCadence() {
        lastPresentNanos = 0L
    }

    fun onSurfaceAttached(surfaceIdentity: Int, width: Int, height: Int) {
        val contextChanged = surfaceIdentity != attachedSurfaceToken ||
            width != surfaceWidth ||
            height != surfaceHeight
        attachedSurfaceToken = surfaceIdentity
        surfaceWidth = width
        surfaceHeight = height
        lastPresentNanos = 0L
        if (contextChanged) {
            resetStats()
        }
    }

    fun onSurfaceResized(width: Int, height: Int): Boolean {
        if (width == surfaceWidth && height == surfaceHeight) return false
        surfaceWidth = width
        surfaceHeight = height
        resetStats()
        return true
    }

    fun onSurfaceDetached() {
        attachedSurfaceToken = 0
        lastPresentNanos = 0L
        pacingTracker.onDiscontinuity()
    }

    fun onBloomStateApplied(bloomActive: Boolean): Boolean {
        val prev = activeBloomEnabled
        activeBloomEnabled = bloomActive
        if (prev != null && prev != bloomActive) {
            resetStats()
            return true
        }
        return false
    }

    fun onPackageActivated(bloomActive: Boolean) {
        activeBloomEnabled = bloomActive
        resetStats()
    }

    fun onInvalidatingStateTransition() {
        activeBloomEnabled = null
        lastPresentNanos = 0L
        resetStats()
    }

    fun resetStats() {
        cpuTracker.reset()
        pacingTracker.reset()
        pacingTracker.setDisplayRefreshRate(physicalDisplayHz.toDouble(), isDisplayHzFallback)
        pacingTracker.setTargetFps(effectiveTargetFps.toDouble())
        onResetGpuStats()
    }

    companion object {
        const val FALLBACK_DISPLAY_HZ: Float = 60.0f
        const val MIN_VALID_DISPLAY_HZ: Float = 10.0f
        const val MAX_VALID_DISPLAY_HZ: Float = 1_000.0f
        private const val DISPLAY_HZ_EPSILON: Float = 0.05f

        private fun nanosForRate(hz: Float): Long {
            val safeHz = if (hz.isFinite() && hz > 0f) hz.toDouble() else FALLBACK_DISPLAY_HZ.toDouble()
            return (1_000_000_000.0 / safeHz).toLong().coerceAtLeast(1L)
        }
    }
}

