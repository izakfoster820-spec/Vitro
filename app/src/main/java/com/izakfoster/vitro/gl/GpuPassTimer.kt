package com.izakfoster.vitro.gl

import android.opengl.GLES30

enum class GpuPass {
    SCENE,
    BLOOM,
    COMPOSITE,
}

/**
 * Distinct reporting states for each independently timed GPU pass.
 *
 * [SKIPPED] (e.g. Bloom disabled) is explicitly separated from [MEASURED] so a disabled pass
 * is never conflated with a measured `0.0 ms` GPU query result.
 */
enum class GpuPassState(val label: String) {
    UNAVAILABLE("N/A"),
    NO_SAMPLES("Waiting"),
    INSUFFICIENT_SAMPLES("Insufficient"),
    SKIPPED("Skipped (disabled)"),
    MEASURED("Measured"),
}

data class GpuPassStats(
    val pass: GpuPass,
    val state: GpuPassState = GpuPassState.UNAVAILABLE,
    val p50Ms: Double? = null,
    val p95Ms: Double? = null,
    val sampleCount: Int = 0,
    val skippedDisabledFrames: Long = 0L,
    val skippedRingFullCount: Long = 0L,
    val disjointInvalidatedCount: Long = 0L,
    val invalidResultCount: Long = 0L,
    val warmupSkippedDisabledFrames: Long = 0L,
    val warmupSkippedRingFullCount: Long = 0L,
    val warmupDisjointInvalidatedCount: Long = 0L,
    val warmupInvalidResultCount: Long = 0L,
)

/**
 * Snapshot of independent GPU pass timings and query-ring health counters.
 *
 * Individual pass durations are NEVER summed into a fabricated total GPU frame time.
 * Sustained counters exclude warm-up frames; warm-up and context-lifetime counters are
 * reported separately so warm-up churn never pollutes sustained diagnostics.
 */
data class GpuTimingSnapshot(
    val extensionAdvertised: Boolean = false,
    val supported: Boolean = false,
    val counterBits: Int = 0,
    val unavailableReason: String? = "Not probed",
    val minSustainedSamples: Int = GpuPassTimer.DEFAULT_MIN_SUSTAINED_SAMPLES,
    val scene: GpuPassStats = GpuPassStats(GpuPass.SCENE),
    val bloom: GpuPassStats = GpuPassStats(GpuPass.BLOOM),
    val composite: GpuPassStats = GpuPassStats(GpuPass.COMPOSITE),
    val disjointEventsCount: Long = 0L,
    val totalDisjointInvalidatedCount: Long = 0L,
    val totalSkippedRingFullCount: Long = 0L,
    val totalInvalidResultCount: Long = 0L,
    val warmupDisjointEventsCount: Long = 0L,
    val totalWarmupDisjointInvalidatedCount: Long = 0L,
    val totalWarmupSkippedRingFullCount: Long = 0L,
    val totalWarmupInvalidResultCount: Long = 0L,
    val lifetimeDisjointEventsCount: Long = 0L,
)

sealed interface QueryAvailableResult {
    data class Ok(val available: Boolean) : QueryAvailableResult
    data class GlError(val errorCode: Int) : QueryAvailableResult
}

sealed interface QueryDurationResult {
    data class Ok(val durationNanos: Long, val saturated: Boolean) : QueryDurationResult
    data class GlError(val errorCode: Int) : QueryDurationResult
}

sealed interface DisjointResult {
    data class Ok(val disjoint: Boolean) : DisjointResult
    data class GlError(val errorCode: Int) : DisjointResult
}

/**
 * Minimal GL seam separating the pure-JVM GPU query ring state machine from `GLES30` calls.
 */
interface GpuTimerBackend {
    fun genQueries(count: Int): IntArray
    fun deleteQueries(ids: IntArray)
    fun beginTimeElapsedQuery(queryId: Int): Int
    fun endTimeElapsedQuery(): Int
    fun isQueryResultAvailable(queryId: Int): QueryAvailableResult
    fun getQueryResultNanos(queryId: Int): QueryDurationResult
    fun checkAndClearDisjoint(): DisjointResult
}

/**
 * Low-level GLES call seam for unit-testing sticky GL error boundary isolation inside
 * [Gles30GpuTimerBackend] on pure JVM without EGL.
 */
internal interface GlesTimerCalls {
    fun glGenQueries(n: Int, ids: IntArray, offset: Int)
    fun glDeleteQueries(n: Int, ids: IntArray, offset: Int)
    fun glBeginQuery(target: Int, id: Int)
    fun glEndQuery(target: Int)
    fun glGetQueryObjectuiv(id: Int, pname: Int, params: IntArray, offset: Int)
    fun glGetIntegerv(pname: Int, params: IntArray, offset: Int)
    fun glGetError(): Int
}

private object AndroidGles30TimerCalls : GlesTimerCalls {
    override fun glGenQueries(n: Int, ids: IntArray, offset: Int) {
        GLES30.glGenQueries(n, ids, offset)
    }

    override fun glDeleteQueries(n: Int, ids: IntArray, offset: Int) {
        GLES30.glDeleteQueries(n, ids, offset)
    }

    override fun glBeginQuery(target: Int, id: Int) {
        GLES30.glBeginQuery(target, id)
    }

    override fun glEndQuery(target: Int) {
        GLES30.glEndQuery(target)
    }

    override fun glGetQueryObjectuiv(id: Int, pname: Int, params: IntArray, offset: Int) {
        GLES30.glGetQueryObjectuiv(id, pname, params, offset)
    }

    override fun glGetIntegerv(pname: Int, params: IntArray, offset: Int) {
        GLES30.glGetIntegerv(pname, params, offset)
    }

    override fun glGetError(): Int = GLES30.glGetError()
}

/**
 * Production Android OpenGL ES 3.0 backend for `GL_EXT_disjoint_timer_query`.
 *
 * Android's Java `android.opengl.GLES30` wrapper exposes `glGenQueries`, `glDeleteQueries`,
 * `glBeginQuery`, `glEndQuery`, and 32-bit unsigned `glGetQueryObjectuiv` (not 64-bit
 * `glGetQueryObjectui64vEXT`). A 32-bit unsigned nanosecond value spans 0..4,294,967,295 ns
 * (~4.295 s); saturated `0xFFFFFFFF` results are flagged and excluded from percentiles.
 *
 * Error ownership boundary: before EVERY timer GL call, any pending sticky context error is
 * flushed and forwarded to [onUpstreamGlError] so rendering errors are preserved for the
 * renderer's error tracking and are NEVER misattributed to timer-query calls. Only an error
 * raised immediately after a verified-clean timer GL call is attributed to the timer.
 *
 * All methods must be called exclusively on the GL render thread with a current context.
 */
class Gles30GpuTimerBackend internal constructor(
    private val onUpstreamGlError: (errorCode: Int, boundary: String) -> Unit,
    private val gl: GlesTimerCalls,
) : GpuTimerBackend {

    constructor(
        onUpstreamGlError: (errorCode: Int, boundary: String) -> Unit = { _, _ -> },
    ) : this(onUpstreamGlError, AndroidGles30TimerCalls)

    private val singleBuf = IntArray(1)

    override fun genQueries(count: Int): IntArray {
        if (count <= 0) return IntArray(0)
        flushUpstreamErrors("genQueries")
        val ids = IntArray(count)
        gl.glGenQueries(count, ids, 0)
        val err = readOwnGlError()
        if (err != GL_NO_ERROR || ids.any { it == 0 }) {
            val nonZero = ids.filter { it != 0 }.toIntArray()
            if (nonZero.isNotEmpty()) {
                gl.glDeleteQueries(nonZero.size, nonZero, 0)
                drainOwnErrors()
            }
            return IntArray(0)
        }
        return ids
    }

    override fun deleteQueries(ids: IntArray) {
        val nonZero = ids.filter { it != 0 }.toIntArray()
        if (nonZero.isEmpty()) return
        flushUpstreamErrors("deleteQueries")
        gl.glDeleteQueries(nonZero.size, nonZero, 0)
        drainOwnErrors()
    }

    override fun beginTimeElapsedQuery(queryId: Int): Int {
        flushUpstreamErrors("beginTimeElapsedQuery")
        gl.glBeginQuery(GlCaps.GL_TIME_ELAPSED_EXT, queryId)
        return readOwnGlError()
    }

    override fun endTimeElapsedQuery(): Int {
        flushUpstreamErrors("endTimeElapsedQuery")
        gl.glEndQuery(GlCaps.GL_TIME_ELAPSED_EXT)
        return readOwnGlError()
    }

    override fun isQueryResultAvailable(queryId: Int): QueryAvailableResult {
        flushUpstreamErrors("isQueryResultAvailable")
        singleBuf[0] = 0
        gl.glGetQueryObjectuiv(queryId, GL_QUERY_RESULT_AVAILABLE, singleBuf, 0)
        val err = readOwnGlError()
        if (err != GL_NO_ERROR) {
            return QueryAvailableResult.GlError(err)
        }
        return QueryAvailableResult.Ok(singleBuf[0] != 0)
    }

    override fun getQueryResultNanos(queryId: Int): QueryDurationResult {
        flushUpstreamErrors("getQueryResultNanos")
        singleBuf[0] = 0
        gl.glGetQueryObjectuiv(queryId, GL_QUERY_RESULT, singleBuf, 0)
        val err = readOwnGlError()
        if (err != GL_NO_ERROR) {
            return QueryDurationResult.GlError(err)
        }
        val unsignedNanos = singleBuf[0].toLong() and UNSIGNED_INT_MASK
        val saturated = unsignedNanos == UNSIGNED_INT_MASK
        return QueryDurationResult.Ok(durationNanos = unsignedNanos, saturated = saturated)
    }

    override fun checkAndClearDisjoint(): DisjointResult {
        flushUpstreamErrors("checkAndClearDisjoint")
        singleBuf[0] = 0
        gl.glGetIntegerv(GlCaps.GL_GPU_DISJOINT_EXT, singleBuf, 0)
        val err = readOwnGlError()
        if (err != GL_NO_ERROR) {
            return DisjointResult.GlError(err)
        }
        return DisjointResult.Ok(singleBuf[0] != 0)
    }

    private fun flushUpstreamErrors(boundary: String) {
        var err = gl.glGetError()
        var guard = 0
        while (err != GL_NO_ERROR && guard < MAX_ERROR_DRAIN_ITERATIONS) {
            onUpstreamGlError(err, boundary)
            err = gl.glGetError()
            guard++
        }
    }

    private fun readOwnGlError(): Int {
        val first = gl.glGetError()
        if (first != GL_NO_ERROR) {
            drainOwnErrors()
        }
        return first
    }

    private fun drainOwnErrors() {
        var guard = 0
        while (gl.glGetError() != GL_NO_ERROR && guard < MAX_ERROR_DRAIN_ITERATIONS) {
            guard++
        }
    }

    companion object {
        private const val GL_NO_ERROR: Int = 0
        private const val GL_QUERY_RESULT: Int = 0x8866
        private const val GL_QUERY_RESULT_AVAILABLE: Int = 0x8867
        private const val UNSIGNED_INT_MASK: Long = 0xFFFF_FFFFL
        private const val MAX_ERROR_DRAIN_ITERATIONS: Int = 16
    }
}

/**
 * Pure-JVM asynchronous ring-buffer state machine for `GL_EXT_disjoint_timer_query`.
 *
 * Manages [slotsPerPass] (default 4) in-flight query slots independently for each [GpuPass]
 * (`SCENE`, `BLOOM`, `COMPOSITE`). Never blocks waiting for an unfinished query, never reuses
 * an unfinished slot, invalidates all affected in-flight queries on GPU disjoint events, and
 * enforces [minSustainedSamples] (default 20) before reporting sustained percentiles.
 */
class GpuPassTimer(
    private val backend: GpuTimerBackend = Gles30GpuTimerBackend(),
    val slotsPerPass: Int = DEFAULT_SLOTS_PER_PASS,
    val windowCapacity: Int = RollingPercentileWindow.DEFAULT_WINDOW_SIZE,
    val minSustainedSamples: Int = DEFAULT_MIN_SUSTAINED_SAMPLES,
) {
    init {
        require(slotsPerPass > 0) { "slotsPerPass must be > 0" }
        require(windowCapacity > 0) { "windowCapacity must be > 0" }
        require(minSustainedSamples in 1..windowCapacity) {
            "minSustainedSamples must be in 1..$windowCapacity, got $minSustainedSamples"
        }
    }

    private enum class SlotState {
        IDLE,
        ACTIVE,
        IN_FLIGHT,
    }

    private class QuerySlot(
        var queryId: Int = 0,
        var state: SlotState = SlotState.IDLE,
        var invalidatedByDisjoint: Boolean = false,
        var recordInStats: Boolean = true,
        var discarded: Boolean = false,
    )

    private class PassRing(
        val pass: GpuPass,
        slotsPerPass: Int,
        windowCapacity: Int,
    ) {
        val slots: Array<QuerySlot> = Array(slotsPerPass) { QuerySlot() }
        val availableThisPoll: BooleanArray = BooleanArray(slotsPerPass)
        val window: RollingPercentileWindow = RollingPercentileWindow(windowCapacity)
        var nextSlotCursor: Int = 0
        var lastFrameSkippedDisabled: Boolean = false
        var skippedDisabledFrames: Long = 0L
        var skippedRingFullCount: Long = 0L
        var disjointInvalidatedCount: Long = 0L
        var invalidResultCount: Long = 0L
        var warmupSkippedDisabledFrames: Long = 0L
        var warmupSkippedRingFullCount: Long = 0L
        var warmupDisjointInvalidatedCount: Long = 0L
        var warmupInvalidResultCount: Long = 0L

        fun resetStatsKeepingInFlight() {
            window.clear()
            lastFrameSkippedDisabled = false
            skippedDisabledFrames = 0L
            skippedRingFullCount = 0L
            disjointInvalidatedCount = 0L
            invalidResultCount = 0L
            warmupSkippedDisabledFrames = 0L
            warmupSkippedRingFullCount = 0L
            warmupDisjointInvalidatedCount = 0L
            warmupInvalidResultCount = 0L
            for (slot in slots) {
                if (slot.state != SlotState.IDLE) {
                    slot.discarded = true
                    slot.recordInStats = false
                }
            }
        }

        fun clearAll() {
            window.clear()
            nextSlotCursor = 0
            lastFrameSkippedDisabled = false
            skippedDisabledFrames = 0L
            skippedRingFullCount = 0L
            disjointInvalidatedCount = 0L
            invalidResultCount = 0L
            warmupSkippedDisabledFrames = 0L
            warmupSkippedRingFullCount = 0L
            warmupDisjointInvalidatedCount = 0L
            warmupInvalidResultCount = 0L
            for (i in slots.indices) {
                availableThisPoll[i] = false
                val slot = slots[i]
                slot.queryId = 0
                slot.state = SlotState.IDLE
                slot.invalidatedByDisjoint = false
                slot.recordInStats = true
                slot.discarded = false
            }
        }
    }

    private val passRings: Array<PassRing> = arrayOf(
        PassRing(GpuPass.SCENE, slotsPerPass, windowCapacity),
        PassRing(GpuPass.BLOOM, slotsPerPass, windowCapacity),
        PassRing(GpuPass.COMPOSITE, slotsPerPass, windowCapacity),
    )

    private var extensionAdvertised: Boolean = false
    private var enabled: Boolean = false
    private var counterBits: Int = 0
    private var unavailableReason: String? = "Not probed"

    private var activePass: GpuPass? = null
    private var activeSlot: QuerySlot? = null
    private var disjointEventsCount: Long = 0L
    private var warmupDisjointEventsCount: Long = 0L
    private var lifetimeDisjointEventsCount: Long = 0L

    val isEnabled: Boolean
        get() = enabled

    /**
     * Initializes the query ring for a newly created/rebuilt GL context.
     * Deletes any previously allocated query handles first.
     */
    fun init(support: GpuTimerQuerySupport) {
        release()
        extensionAdvertised = support.extensionAdvertised
        counterBits = support.counterBits

        if (!support.supported) {
            enabled = false
            unavailableReason = support.unavailableReason ?: "GPU timer queries unavailable"
            return
        }

        val totalQueries = slotsPerPass * passRings.size
        val ids = backend.genQueries(totalQueries)
        if (ids.size != totalQueries || ids.any { it == 0 }) {
            if (ids.isNotEmpty()) {
                backend.deleteQueries(ids)
            }
            enabled = false
            unavailableReason = "glGenQueries failed to allocate $totalQueries timer queries"
            return
        }

        var idx = 0
        for (ring in passRings) {
            for (slot in ring.slots) {
                slot.queryId = ids[idx++]
                slot.state = SlotState.IDLE
                slot.invalidatedByDisjoint = false
                slot.recordInStats = true
                slot.discarded = false
            }
        }

        // Clear any pre-existing driver disjoint bit before the first query is started.
        when (val disjointCheck = backend.checkAndClearDisjoint()) {
            is DisjointResult.GlError -> {
                disableWithGlError("glGetIntegerv(GL_GPU_DISJOINT_EXT)", disjointCheck.errorCode)
                return
            }
            is DisjointResult.Ok -> Unit
        }

        enabled = true
        unavailableReason = null
    }

    /**
     * Non-blocking poll of all in-flight timer queries across Scene, Bloom, and Composite.
     *
     * Must be called on the GL render thread once per frame before opening new pass queries.
     * Never calls [GpuTimerBackend.getQueryResultNanos] unless [GpuTimerBackend.isQueryResultAvailable]
     * returned `true`. Performs a single `GL_GPU_DISJOINT_EXT` check per polling cycle AFTER
     * checking slot availability and BEFORE reading any query results.
     */
    fun pollCompletedQueries(isSustainedPhase: Boolean = true) {
        if (!enabled) return

        // Phase 1: non-blocking availability probe for all IN_FLIGHT slots.
        for (ring in passRings) {
            for (i in ring.slots.indices) {
                ring.availableThisPoll[i] = false
                val slot = ring.slots[i]
                if (slot.state != SlotState.IN_FLIGHT) continue

                when (val avail = backend.isQueryResultAvailable(slot.queryId)) {
                    is QueryAvailableResult.GlError -> {
                        disableWithGlError("glGetQueryObjectuiv(GL_QUERY_RESULT_AVAILABLE)", avail.errorCode)
                        return
                    }
                    is QueryAvailableResult.Ok -> {
                        if (avail.available) {
                            ring.availableThisPoll[i] = true
                        }
                    }
                }
            }
        }

        // Phase 2: single GL_GPU_DISJOINT_EXT check per poll cycle after confirming availability
        // and before retrieving any completed query results.
        if (!checkDisjointAndMarkInFlight(isSustainedPhase)) return

        // Phase 3: retire completed queries, discarding any marked disjoint or saturated.
        for (ring in passRings) {
            for (i in ring.slots.indices) {
                if (!ring.availableThisPoll[i]) continue
                ring.availableThisPoll[i] = false
                val slot = ring.slots[i]
                if (slot.state != SlotState.IN_FLIGHT) continue

                if (slot.discarded) {
                    slot.state = SlotState.IDLE
                    slot.invalidatedByDisjoint = false
                    slot.discarded = false
                    continue
                }

                if (slot.invalidatedByDisjoint) {
                    if (slot.recordInStats) {
                        ring.disjointInvalidatedCount++
                    } else {
                        ring.warmupDisjointInvalidatedCount++
                    }
                    slot.state = SlotState.IDLE
                    slot.invalidatedByDisjoint = false
                    continue
                }

                when (val result = backend.getQueryResultNanos(slot.queryId)) {
                    is QueryDurationResult.GlError -> {
                        disableWithGlError("glGetQueryObjectuiv(GL_QUERY_RESULT)", result.errorCode)
                        return
                    }
                    is QueryDurationResult.Ok -> {
                        val shouldRecord = slot.recordInStats
                        slot.state = SlotState.IDLE
                        slot.invalidatedByDisjoint = false
                        if (result.saturated || result.durationNanos < 0L) {
                            if (shouldRecord) {
                                ring.invalidResultCount++
                            } else {
                                ring.warmupInvalidResultCount++
                            }
                        } else if (shouldRecord) {
                            val durationMs = result.durationNanos / NANOS_PER_MS
                            if (!ring.window.add(durationMs)) {
                                ring.invalidResultCount++
                            }
                        }
                    }
                }
            }
        }
    }

    /**
     * Begins timing [pass] using an idle query slot from its ring buffer.
     *
     * @param recordInStats When `false` (e.g., during warm-up), the query still executes to exercise
     *   the ring but its completed result is excluded from the sustained percentile window.
     * @return `true` if a query was started, `false` if disabled, another pass is active, or the
     *   pass's ring buffer is full (all slots still in flight).
     */
    fun beginPass(pass: GpuPass, recordInStats: Boolean = true): Boolean {
        if (!enabled) return false
        val ring = ringFor(pass)
        ring.lastFrameSkippedDisabled = false

        if (activePass != null || activeSlot != null) {
            if (recordInStats) ring.skippedRingFullCount++ else ring.warmupSkippedRingFullCount++
            return false
        }

        val slot = acquireIdleSlot(ring)
        if (slot == null) {
            if (recordInStats) ring.skippedRingFullCount++ else ring.warmupSkippedRingFullCount++
            return false
        }

        val err = backend.beginTimeElapsedQuery(slot.queryId)
        if (err != GL_NO_ERROR) {
            disableWithGlError("glBeginQuery(GL_TIME_ELAPSED_EXT)", err)
            return false
        }

        slot.state = SlotState.ACTIVE
        slot.invalidatedByDisjoint = false
        slot.recordInStats = recordInStats
        slot.discarded = false
        activePass = pass
        activeSlot = slot
        return true
    }

    /**
     * Ends the currently active timer query for [pass] and moves its slot to `IN_FLIGHT`.
     */
    fun endPass(pass: GpuPass) {
        if (!enabled) return
        if (activePass != pass) return
        val slot = activeSlot ?: return
        activePass = null
        activeSlot = null

        val err = backend.endTimeElapsedQuery()
        if (err != GL_NO_ERROR) {
            slot.state = SlotState.IDLE
            disableWithGlError("glEndQuery(GL_TIME_ELAPSED_EXT)", err)
            return
        }

        slot.state = SlotState.IN_FLIGHT
    }

    /**
     * Records that [pass] was intentionally skipped because the feature is disabled (e.g. Bloom off).
     * Clears any prior measured samples for [pass] and discards any non-idle slots so stale queries
     * cannot retire into a future sustained window, and never inserts a synthetic `0.0 ms` sample.
     */
    fun recordPassSkipped(pass: GpuPass, recordInStats: Boolean = true) {
        val ring = ringFor(pass)
        ring.lastFrameSkippedDisabled = true
        ring.window.clear()
        for (slot in ring.slots) {
            if (slot.state != SlotState.IDLE) {
                slot.discarded = true
                slot.recordInStats = false
            }
        }
        if (recordInStats) {
            ring.skippedDisabledFrames++
        } else {
            ring.warmupSkippedDisabledFrames++
        }
    }

    /**
     * Resets accumulated percentile statistics (e.g., on tier change, package switch, or gate reopen)
     * while preserving allocated GL query handles and [lifetimeDisjointEventsCount]. Any in-flight
     * queries from the previous session are tagged `recordInStats = false` so they still retire
     * cleanly without polluting the new session.
     */
    fun resetStats() {
        disjointEventsCount = 0L
        warmupDisjointEventsCount = 0L
        for (ring in passRings) {
            ring.resetStatsKeepingInFlight()
        }
    }

    /**
     * Resets all query-ring state after EGL context loss without issuing GL delete calls on an
     * invalidated context.
     */
    fun onContextLost() {
        activePass = null
        activeSlot = null
        enabled = false
        unavailableReason = "EGL context lost"
        disjointEventsCount = 0L
        warmupDisjointEventsCount = 0L
        lifetimeDisjointEventsCount = 0L
        for (ring in passRings) {
            ring.clearAll()
        }
    }

    /**
     * Deletes all allocated GL query objects (on a live GL context) and resets state.
     */
    fun release() {
        if (activePass != null) {
            backend.endTimeElapsedQuery()
            activePass = null
            activeSlot = null
        }

        val idsToDelete = collectAllocatedQueryIds()
        if (idsToDelete.isNotEmpty()) {
            backend.deleteQueries(idsToDelete)
        }

        enabled = false
        disjointEventsCount = 0L
        warmupDisjointEventsCount = 0L
        lifetimeDisjointEventsCount = 0L
        for (ring in passRings) {
            ring.clearAll()
        }
    }

    fun snapshot(): GpuTimingSnapshot {
        val sceneStats = buildPassStats(passRings[GpuPass.SCENE.ordinal])
        val bloomStats = buildPassStats(passRings[GpuPass.BLOOM.ordinal])
        val compositeStats = buildPassStats(passRings[GpuPass.COMPOSITE.ordinal])

        return GpuTimingSnapshot(
            extensionAdvertised = extensionAdvertised,
            supported = enabled,
            counterBits = counterBits,
            unavailableReason = if (enabled) null else unavailableReason,
            minSustainedSamples = minSustainedSamples,
            scene = sceneStats,
            bloom = bloomStats,
            composite = compositeStats,
            disjointEventsCount = disjointEventsCount,
            totalDisjointInvalidatedCount =
                sceneStats.disjointInvalidatedCount +
                    bloomStats.disjointInvalidatedCount +
                    compositeStats.disjointInvalidatedCount,
            totalSkippedRingFullCount =
                sceneStats.skippedRingFullCount +
                    bloomStats.skippedRingFullCount +
                    compositeStats.skippedRingFullCount,
            totalInvalidResultCount =
                sceneStats.invalidResultCount +
                    bloomStats.invalidResultCount +
                    compositeStats.invalidResultCount,
            warmupDisjointEventsCount = warmupDisjointEventsCount,
            totalWarmupDisjointInvalidatedCount =
                sceneStats.warmupDisjointInvalidatedCount +
                    bloomStats.warmupDisjointInvalidatedCount +
                    compositeStats.warmupDisjointInvalidatedCount,
            totalWarmupSkippedRingFullCount =
                sceneStats.warmupSkippedRingFullCount +
                    bloomStats.warmupSkippedRingFullCount +
                    compositeStats.warmupSkippedRingFullCount,
            totalWarmupInvalidResultCount =
                sceneStats.warmupInvalidResultCount +
                    bloomStats.warmupInvalidResultCount +
                    compositeStats.warmupInvalidResultCount,
            lifetimeDisjointEventsCount = lifetimeDisjointEventsCount,
        )
    }

    private fun buildPassStats(ring: PassRing): GpuPassStats {
        if (!enabled) {
            return GpuPassStats(
                pass = ring.pass,
                state = GpuPassState.UNAVAILABLE,
                skippedDisabledFrames = ring.skippedDisabledFrames,
                skippedRingFullCount = ring.skippedRingFullCount,
                disjointInvalidatedCount = ring.disjointInvalidatedCount,
                invalidResultCount = ring.invalidResultCount,
                warmupSkippedDisabledFrames = ring.warmupSkippedDisabledFrames,
                warmupSkippedRingFullCount = ring.warmupSkippedRingFullCount,
                warmupDisjointInvalidatedCount = ring.warmupDisjointInvalidatedCount,
                warmupInvalidResultCount = ring.warmupInvalidResultCount,
            )
        }
        if (ring.lastFrameSkippedDisabled) {
            return GpuPassStats(
                pass = ring.pass,
                state = GpuPassState.SKIPPED,
                p50Ms = null,
                p95Ms = null,
                sampleCount = 0,
                skippedDisabledFrames = ring.skippedDisabledFrames,
                skippedRingFullCount = ring.skippedRingFullCount,
                disjointInvalidatedCount = ring.disjointInvalidatedCount,
                invalidResultCount = ring.invalidResultCount,
                warmupSkippedDisabledFrames = ring.warmupSkippedDisabledFrames,
                warmupSkippedRingFullCount = ring.warmupSkippedRingFullCount,
                warmupDisjointInvalidatedCount = ring.warmupDisjointInvalidatedCount,
                warmupInvalidResultCount = ring.warmupInvalidResultCount,
            )
        }
        val sampleCount = ring.window.count
        if (sampleCount == 0) {
            return GpuPassStats(
                pass = ring.pass,
                state = GpuPassState.NO_SAMPLES,
                skippedDisabledFrames = ring.skippedDisabledFrames,
                skippedRingFullCount = ring.skippedRingFullCount,
                disjointInvalidatedCount = ring.disjointInvalidatedCount,
                invalidResultCount = ring.invalidResultCount,
                warmupSkippedDisabledFrames = ring.warmupSkippedDisabledFrames,
                warmupSkippedRingFullCount = ring.warmupSkippedRingFullCount,
                warmupDisjointInvalidatedCount = ring.warmupDisjointInvalidatedCount,
                warmupInvalidResultCount = ring.warmupInvalidResultCount,
            )
        }
        if (sampleCount < minSustainedSamples) {
            return GpuPassStats(
                pass = ring.pass,
                state = GpuPassState.INSUFFICIENT_SAMPLES,
                p50Ms = null,
                p95Ms = null,
                sampleCount = sampleCount,
                skippedDisabledFrames = ring.skippedDisabledFrames,
                skippedRingFullCount = ring.skippedRingFullCount,
                disjointInvalidatedCount = ring.disjointInvalidatedCount,
                invalidResultCount = ring.invalidResultCount,
                warmupSkippedDisabledFrames = ring.warmupSkippedDisabledFrames,
                warmupSkippedRingFullCount = ring.warmupSkippedRingFullCount,
                warmupDisjointInvalidatedCount = ring.warmupDisjointInvalidatedCount,
                warmupInvalidResultCount = ring.warmupInvalidResultCount,
            )
        }
        val percentiles = ring.window.snapshotPercentiles()
        return GpuPassStats(
            pass = ring.pass,
            state = GpuPassState.MEASURED,
            p50Ms = percentiles.p50,
            p95Ms = percentiles.p95,
            sampleCount = sampleCount,
            skippedDisabledFrames = ring.skippedDisabledFrames,
            skippedRingFullCount = ring.skippedRingFullCount,
            disjointInvalidatedCount = ring.disjointInvalidatedCount,
            invalidResultCount = ring.invalidResultCount,
            warmupSkippedDisabledFrames = ring.warmupSkippedDisabledFrames,
            warmupSkippedRingFullCount = ring.warmupSkippedRingFullCount,
            warmupDisjointInvalidatedCount = ring.warmupDisjointInvalidatedCount,
            warmupInvalidResultCount = ring.warmupInvalidResultCount,
        )
    }

    private fun checkDisjointAndMarkInFlight(isSustainedPhase: Boolean): Boolean {
        return when (val check = backend.checkAndClearDisjoint()) {
            is DisjointResult.GlError -> {
                disableWithGlError("glGetIntegerv(GL_GPU_DISJOINT_EXT)", check.errorCode)
                false
            }
            is DisjointResult.Ok -> {
                if (check.disjoint) {
                    var hasSustainedInFlight = false
                    var hasWarmupInFlight = false
                    for (ring in passRings) {
                        for (slot in ring.slots) {
                            if (slot.state == SlotState.IN_FLIGHT || slot.state == SlotState.ACTIVE) {
                                if (!slot.discarded && !slot.invalidatedByDisjoint) {
                                    if (slot.recordInStats) {
                                        hasSustainedInFlight = true
                                    } else {
                                        hasWarmupInFlight = true
                                    }
                                }
                                slot.invalidatedByDisjoint = true
                            }
                        }
                    }
                    lifetimeDisjointEventsCount++
                    val attributeToSustained = when {
                        hasSustainedInFlight -> true
                        hasWarmupInFlight -> false
                        else -> isSustainedPhase
                    }
                    if (attributeToSustained) {
                        disjointEventsCount++
                    } else {
                        warmupDisjointEventsCount++
                    }
                }
                true
            }
        }
    }

    private fun acquireIdleSlot(ring: PassRing): QuerySlot? {
        val count = ring.slots.size
        for (offset in 0 until count) {
            val idx = (ring.nextSlotCursor + offset) % count
            val slot = ring.slots[idx]
            if (slot.state == SlotState.IDLE && slot.queryId != 0) {
                ring.nextSlotCursor = (idx + 1) % count
                return slot
            }
        }
        return null
    }

    private fun disableWithGlError(operation: String, errorCode: Int) {
        val reason = "$operation failed with GL error 0x${errorCode.toString(16)}"
        release()
        unavailableReason = reason
    }

    private fun collectAllocatedQueryIds(): IntArray {
        val ids = ArrayList<Int>(passRings.size * slotsPerPass)
        for (ring in passRings) {
            for (slot in ring.slots) {
                if (slot.queryId != 0) {
                    ids.add(slot.queryId)
                }
            }
        }
        return ids.toIntArray()
    }

    private fun ringFor(pass: GpuPass): PassRing = passRings[pass.ordinal]

    companion object {
        const val DEFAULT_SLOTS_PER_PASS: Int = 4
        const val DEFAULT_MIN_SUSTAINED_SAMPLES: Int = CpuFrameStatsTracker.DEFAULT_MIN_SUSTAINED_SAMPLES
        private const val GL_NO_ERROR: Int = 0
        private const val NANOS_PER_MS: Double = 1_000_000.0
    }
}
