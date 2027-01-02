package com.izakfoster.vitro.debug

import android.os.Process
import android.util.Log
import com.izakfoster.vitro.BuildConfig
import com.izakfoster.vitro.core.Clock
import com.izakfoster.vitro.core.SystemClock
import com.izakfoster.vitro.gl.FrameStats
import com.izakfoster.vitro.gl.GpuPassState
import com.izakfoster.vitro.gl.GpuPassStats
import com.izakfoster.vitro.gl.RenderState
import com.izakfoster.vitro.gl.TierProfile
import com.izakfoster.vitro.signals.ThermalStatus
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToLong

data class CompileTraceContext(
    val sessionId: String,
    val source: String,
    val packageId: String?,
    val compileSeq: Int,
    val compileKind: String,
    val contextGeneration: Int,
    val visible: Boolean?,
    val gateOpen: Boolean?,
)

/**
 * Temporary debug-only Logcat instrumentation for Stage 2.3b device experiments.
 *
 * Strictly guarded by [BuildConfig.DEBUG] (or injected `enabled` flag in unit tests).
 * Emits single-line compact JSON records to Logcat only — zero file I/O, zero UI, zero
 * persistent state, and zero background polling timers.
 */
object Stage23bExperimentLogger {
    const val TAG_EVENT: String = "VitroExpEvent"
    const val TAG_SNAPSHOT: String = "VitroExpSnap"
    const val SNAPSHOT_INTERVAL_NANOS: Long = 5_000_000_000L
    const val UNAVAILABLE: String = "unavailable"
    const val WINDOW_MODEL: String = "rolling_300_frames_not_cumulative"

    private val sessionCounter = AtomicLong(0L)
    private val compactJson = Json {
        prettyPrint = false
        encodeDefaults = true
    }

    internal val defaultLogSink: (String, String) -> Unit = { tag, message ->
        try {
            Log.i(tag, message)
        } catch (_: RuntimeException) {
            // Pure-JVM unit tests run against the debug variant without mocked android.util.Log.
        }
    }

    fun newSessionId(source: String, suffix: String? = null): String {
        val seq = sessionCounter.incrementAndGet()
        val pid = safePid()
        val pidPart = if (pid >= 0) "p$pid" else "pna"
        return if (suffix.isNullOrBlank()) {
            "$source-$pidPart-s$seq"
        } else {
            "$source-$suffix-$pidPart-s$seq"
        }
    }

    fun logCompileStart(
        ctx: CompileTraceContext,
        clock: Clock = SystemClock,
        enabled: Boolean = BuildConfig.DEBUG,
        logSink: (String, String) -> Unit = defaultLogSink,
    ): Long {
        if (!enabled) return 0L
        val startMonoNanos = clock.monotonicNanos()
        val startWallMs = clock.currentTimeMillis()
        val obj = buildJsonObject {
            put("event", "COMPILE_START")
            put("tsMs", startWallMs)
            put("monoMs", round3(startMonoNanos / NANOS_PER_MS))
            put("pid", pidJson())
            put("sessionId", ctx.sessionId)
            put("source", ctx.source)
            put("packageId", ctx.packageId?.takeIf { it.isNotBlank() } ?: UNAVAILABLE)
            put("compileKind", ctx.compileKind)
            put("compileSeq", ctx.compileSeq)
            put("contextGeneration", ctx.contextGeneration)
            put("thread", Thread.currentThread().name)
            put("visible", boolOrUnavailable(ctx.visible))
            put("gateOpen", boolOrUnavailable(ctx.gateOpen))
        }
        emit(TAG_EVENT, obj, logSink)
        return startMonoNanos
    }

    fun logCompileEnd(
        ctx: CompileTraceContext,
        startMonoNanos: Long,
        success: Boolean,
        errorStage: String? = null,
        clock: Clock = SystemClock,
        enabled: Boolean = BuildConfig.DEBUG,
        logSink: (String, String) -> Unit = defaultLogSink,
    ) {
        if (!enabled) return
        val endMonoNanos = clock.monotonicNanos()
        val endWallMs = clock.currentTimeMillis()
        val durationNs = (endMonoNanos - startMonoNanos).coerceAtLeast(0L)
        val obj = buildJsonObject {
            put("event", if (success) "COMPILE_END" else "COMPILE_FAILURE")
            put("outcome", if (success) "SUCCESS" else "FAILURE")
            if (!success) {
                put("errorStage", errorStage?.takeIf { it.isNotBlank() } ?: UNAVAILABLE)
            }
            put("tsMs", endWallMs)
            put("monoMs", round3(endMonoNanos / NANOS_PER_MS))
            put("durationMs", round3(durationNs / NANOS_PER_MS))
            put("durationNs", durationNs)
            put("pid", pidJson())
            put("sessionId", ctx.sessionId)
            put("source", ctx.source)
            put("packageId", ctx.packageId?.takeIf { it.isNotBlank() } ?: UNAVAILABLE)
            put("compileKind", ctx.compileKind)
            put("compileSeq", ctx.compileSeq)
            put("contextGeneration", ctx.contextGeneration)
            put("thread", Thread.currentThread().name)
            put("visible", boolOrUnavailable(ctx.visible))
            put("gateOpen", boolOrUnavailable(ctx.gateOpen))
        }
        emit(TAG_EVENT, obj, logSink)
    }

    internal fun compileKindForSeq(seq: Int): String = when {
        seq == 1 -> "INITIAL"
        seq > 1 -> "SUBSEQUENT"
        else -> "UNKNOWN"
    }

    internal fun untrackedCompileContext(): CompileTraceContext = CompileTraceContext(
        sessionId = "untracked",
        source = UNAVAILABLE,
        packageId = null,
        compileSeq = 0,
        compileKind = "UNKNOWN",
        contextGeneration = 0,
        visible = null,
        gateOpen = null,
    )

    internal fun emit(tag: String, payload: JsonObject, logSink: (String, String) -> Unit) {
        logSink(tag, compactJson.encodeToString(JsonObject.serializer(), payload))
    }

    internal fun safePid(): Int = try {
        Process.myPid()
    } catch (_: RuntimeException) {
        -1
    }

    internal fun pidJson(): JsonElement {
        val pid = safePid()
        return if (pid >= 0) JsonPrimitive(pid) else JsonPrimitive(UNAVAILABLE)
    }

    internal fun boolOrUnavailable(value: Boolean?): JsonElement =
        if (value != null) JsonPrimitive(value) else JsonPrimitive(UNAVAILABLE)

    internal fun stringOrUnavailable(value: String?): JsonElement =
        if (!value.isNullOrBlank()) JsonPrimitive(value) else JsonPrimitive(UNAVAILABLE)

    internal fun roundedOrUnavailable(value: Double?, decimals: Int): JsonElement {
        if (value == null || !value.isFinite()) return JsonPrimitive(UNAVAILABLE)
        var factor = 1.0
        repeat(decimals) { factor *= 10.0 }
        val rounded = (value * factor).roundToLong().toDouble() / factor
        return JsonPrimitive(rounded)
    }

    internal fun round3(value: Double): Double = (value * 1_000.0).roundToLong().toDouble() / 1_000.0

    internal const val NANOS_PER_MS: Double = 1_000_000.0
}

/**
 * Per-engine / per-Studio session tracker for Stage 2.3b Experiments 1, 2, and 3.
 *
 * Tracks visibility, engine gate, render-thread gate, surface, and render-active intervals
 * independently and gates periodic ~5 s diagnostic snapshot emissions strictly inside
 * active rendering sessions.
 */
class Stage23bLifecycleTracker(
    val sessionId: String,
    val source: String,
    private val clock: Clock = SystemClock,
    private val enabled: Boolean = BuildConfig.DEBUG,
    private val logSink: (String, String) -> Unit = Stage23bExperimentLogger.defaultLogSink,
) {
    private val lock = Any()

    @Volatile
    private var reportedVisible: Boolean? = null

    private var compileSeq: Int = 0

    // Visibility interval
    private var visSeq: Int = 0
    private var visOpen: Boolean = false
    private var visStartMonoNanos: Long = 0L
    private var visStartWallMs: Long = 0L
    private var visLastClosedMonoNanos: Long = 0L

    // Engine / host gate interval
    private var engineGateSeq: Int = 0
    private var engineGateOpen: Boolean = false
    private var engineGateStartMonoNanos: Long = 0L
    private var engineGateStartWallMs: Long = 0L
    private var engineGateLastClosedMonoNanos: Long = 0L

    // RenderThread gate interval
    private var rtGateSeq: Int = 0
    private var rtGateOpen: Boolean = false
    private var rtGateStartMonoNanos: Long = 0L
    private var rtGateStartWallMs: Long = 0L

    // Surface attach/detach interval
    private var surfaceSeq: Int = 0
    private var surfaceAttached: Boolean = false
    private var surfaceStartMonoNanos: Long = 0L
    private var surfaceStartWallMs: Long = 0L
    private var surfaceWidth: Int = 0
    private var surfaceHeight: Int = 0

    // Render-active interval & periodic snapshot cadence
    private var renderSeq: Int = 0
    private var renderActive: Boolean = false
    private var renderStartMonoNanos: Long = 0L
    private var renderStartWallMs: Long = 0L
    private var renderStartFrames: Long = 0L
    private var lastSnapshotMonoNanos: Long = 0L
    private var snapshotSeq: Long = 0L

    fun updateReportedVisibility(visible: Boolean) {
        if (!enabled) return
        reportedVisible = visible
    }

    fun nextCompileContext(
        packageId: String?,
        contextGeneration: Int,
        gateOpen: Boolean,
    ): CompileTraceContext = synchronized(lock) {
        val nextSeq = ++compileSeq
        CompileTraceContext(
            sessionId = sessionId,
            source = source,
            packageId = packageId,
            compileSeq = nextSeq,
            compileKind = Stage23bExperimentLogger.compileKindForSeq(nextSeq),
            contextGeneration = contextGeneration,
            visible = reportedVisible,
            gateOpen = gateOpen,
        )
    }

    fun onLifecycleEvent(
        eventType: String,
        visible: Boolean? = reportedVisible,
        screenInteractive: Boolean? = null,
        surfaceValid: Boolean? = null,
        gateOpen: Boolean? = null,
        detail: String? = null,
    ) {
        if (!enabled) return
        val nowMono = clock.monotonicNanos()
        val nowWall = clock.currentTimeMillis()
        val obj = buildJsonObject {
            put("event", eventType)
            put("tsMs", nowWall)
            put("monoMs", Stage23bExperimentLogger.round3(nowMono / Stage23bExperimentLogger.NANOS_PER_MS))
            put("pid", Stage23bExperimentLogger.pidJson())
            put("sessionId", sessionId)
            put("source", source)
            put("visible", Stage23bExperimentLogger.boolOrUnavailable(visible))
            put("screenInteractive", Stage23bExperimentLogger.boolOrUnavailable(screenInteractive))
            put("surfaceValid", Stage23bExperimentLogger.boolOrUnavailable(surfaceValid))
            put("gateOpen", Stage23bExperimentLogger.boolOrUnavailable(gateOpen))
            if (detail != null) {
                put("detail", detail)
            }
            put("thread", Thread.currentThread().name)
        }
        Stage23bExperimentLogger.emit(Stage23bExperimentLogger.TAG_EVENT, obj, logSink)
    }

    fun onVisibilityChanged(
        visible: Boolean,
        screenInteractive: Boolean?,
        surfaceValid: Boolean?,
        gateOpen: Boolean?,
        reason: String = "CALLBACK",
    ) {
        if (!enabled) return
        val nowMono = clock.monotonicNanos()
        val nowWall = clock.currentTimeMillis()
        val obj = synchronized(lock) {
            reportedVisible = visible
            val changed = visible != visOpen
            var closedDurationMs: Double? = null
            var hiddenDurationMs: Double? = null
            var startTsMs: Long? = null
            var endTsMs: Long? = null
            val activeSeq: Int

            if (visible && !visOpen) {
                if (visLastClosedMonoNanos > 0L) {
                    hiddenDurationMs = Stage23bExperimentLogger.round3(
                        (nowMono - visLastClosedMonoNanos).coerceAtLeast(0L) / Stage23bExperimentLogger.NANOS_PER_MS,
                    )
                }
                visSeq++
                visOpen = true
                visStartMonoNanos = nowMono
                visStartWallMs = nowWall
                startTsMs = nowWall
                activeSeq = visSeq
            } else if (!visible && visOpen) {
                closedDurationMs = Stage23bExperimentLogger.round3(
                    (nowMono - visStartMonoNanos).coerceAtLeast(0L) / Stage23bExperimentLogger.NANOS_PER_MS,
                )
                startTsMs = visStartWallMs
                endTsMs = nowWall
                visOpen = false
                visLastClosedMonoNanos = nowMono
                activeSeq = visSeq
            } else {
                activeSeq = visSeq
            }

            buildJsonObject {
                put("event", "VISIBILITY_CHANGED")
                put("tsMs", nowWall)
                put("monoMs", Stage23bExperimentLogger.round3(nowMono / Stage23bExperimentLogger.NANOS_PER_MS))
                put("pid", Stage23bExperimentLogger.pidJson())
                put("sessionId", sessionId)
                put("source", source)
                put("visible", visible)
                put("changed", changed)
                put("visSeq", activeSeq)
                if (startTsMs != null) put("startTsMs", startTsMs)
                if (endTsMs != null) put("endTsMs", endTsMs)
                if (closedDurationMs != null) put("durationMs", closedDurationMs)
                if (hiddenDurationMs != null) put("hiddenDurationMs", hiddenDurationMs)
                put("screenInteractive", Stage23bExperimentLogger.boolOrUnavailable(screenInteractive))
                put("surfaceValid", Stage23bExperimentLogger.boolOrUnavailable(surfaceValid))
                put("gateOpen", Stage23bExperimentLogger.boolOrUnavailable(gateOpen))
                put("reason", reason)
                put("thread", Thread.currentThread().name)
            }
        }
        Stage23bExperimentLogger.emit(Stage23bExperimentLogger.TAG_EVENT, obj, logSink)
    }

    fun onEngineGateTransition(
        open: Boolean,
        visible: Boolean?,
        screenInteractive: Boolean?,
        surfaceValid: Boolean?,
        reason: String = "UPDATE_GATE",
    ) {
        if (!enabled) return
        val nowMono = clock.monotonicNanos()
        val nowWall = clock.currentTimeMillis()
        val obj = synchronized(lock) {
            if (open == engineGateOpen) return
            var durationMs: Double? = null
            var closedDurationMs: Double? = null
            val startTsMs: Long
            var endTsMs: Long? = null
            val activeSeq: Int

            if (open) {
                if (engineGateLastClosedMonoNanos > 0L) {
                    closedDurationMs = Stage23bExperimentLogger.round3(
                        (nowMono - engineGateLastClosedMonoNanos).coerceAtLeast(0L) /
                            Stage23bExperimentLogger.NANOS_PER_MS,
                    )
                }
                engineGateSeq++
                engineGateOpen = true
                engineGateStartMonoNanos = nowMono
                engineGateStartWallMs = nowWall
                startTsMs = nowWall
                activeSeq = engineGateSeq
            } else {
                durationMs = Stage23bExperimentLogger.round3(
                    (nowMono - engineGateStartMonoNanos).coerceAtLeast(0L) / Stage23bExperimentLogger.NANOS_PER_MS,
                )
                startTsMs = engineGateStartWallMs
                endTsMs = nowWall
                engineGateOpen = false
                engineGateLastClosedMonoNanos = nowMono
                activeSeq = engineGateSeq
            }

            buildJsonObject {
                put("event", if (open) "GATE_OPEN" else "GATE_CLOSE")
                put("gateLayer", "engine")
                put("tsMs", nowWall)
                put("monoMs", Stage23bExperimentLogger.round3(nowMono / Stage23bExperimentLogger.NANOS_PER_MS))
                put("pid", Stage23bExperimentLogger.pidJson())
                put("sessionId", sessionId)
                put("source", source)
                put("gateSeq", activeSeq)
                put("gateOpen", open)
                put("startTsMs", startTsMs)
                if (endTsMs != null) put("endTsMs", endTsMs)
                if (durationMs != null) put("durationMs", durationMs)
                if (closedDurationMs != null) put("closedDurationMs", closedDurationMs)
                put("visible", Stage23bExperimentLogger.boolOrUnavailable(visible))
                put("screenInteractive", Stage23bExperimentLogger.boolOrUnavailable(screenInteractive))
                put("surfaceValid", Stage23bExperimentLogger.boolOrUnavailable(surfaceValid))
                put("reason", reason)
                put("thread", Thread.currentThread().name)
            }
        }
        Stage23bExperimentLogger.emit(Stage23bExperimentLogger.TAG_EVENT, obj, logSink)
    }

    fun onRenderThreadGateTransition(
        open: Boolean,
        hasSurface: Boolean,
        renderState: RenderState,
        packageId: String?,
        tier: TierProfile,
        reason: String = if (open) "GATE_OPEN" else "GATE_CLOSE",
    ) {
        if (!enabled) return
        val nowMono = clock.monotonicNanos()
        val nowWall = clock.currentTimeMillis()
        val obj = synchronized(lock) {
            if (open == rtGateOpen) return
            var durationMs: Double? = null
            val startTsMs: Long
            var endTsMs: Long? = null
            val activeSeq: Int

            if (open) {
                rtGateSeq++
                rtGateOpen = true
                rtGateStartMonoNanos = nowMono
                rtGateStartWallMs = nowWall
                startTsMs = nowWall
                activeSeq = rtGateSeq
            } else {
                durationMs = Stage23bExperimentLogger.round3(
                    (nowMono - rtGateStartMonoNanos).coerceAtLeast(0L) / Stage23bExperimentLogger.NANOS_PER_MS,
                )
                startTsMs = rtGateStartWallMs
                endTsMs = nowWall
                rtGateOpen = false
                activeSeq = rtGateSeq
            }

            buildJsonObject {
                put("event", if (open) "RENDER_GATE_OPEN" else "RENDER_GATE_CLOSE")
                put("gateLayer", "render_thread")
                put("tsMs", nowWall)
                put("monoMs", Stage23bExperimentLogger.round3(nowMono / Stage23bExperimentLogger.NANOS_PER_MS))
                put("pid", Stage23bExperimentLogger.pidJson())
                put("sessionId", sessionId)
                put("source", source)
                put("rtGateSeq", activeSeq)
                put("gateOpen", open)
                put("startTsMs", startTsMs)
                if (endTsMs != null) put("endTsMs", endTsMs)
                if (durationMs != null) put("durationMs", durationMs)
                put("visible", Stage23bExperimentLogger.boolOrUnavailable(reportedVisible))
                put("hasSurface", hasSurface)
                put("renderState", renderState.name)
                put("packageId", Stage23bExperimentLogger.stringOrUnavailable(packageId))
                put("tier", tier.name)
                put("reason", reason)
                put("thread", Thread.currentThread().name)
            }
        }
        Stage23bExperimentLogger.emit(Stage23bExperimentLogger.TAG_EVENT, obj, logSink)
    }

    fun onSurfaceAttached(
        width: Int,
        height: Int,
        gateOpen: Boolean,
        renderState: RenderState,
        packageId: String?,
    ) {
        if (!enabled) return
        val nowMono = clock.monotonicNanos()
        val nowWall = clock.currentTimeMillis()
        val closedObj: JsonObject?
        val attachObj: JsonObject
        synchronized(lock) {
            closedObj = if (surfaceAttached) {
                buildSurfaceDetachObjectLocked(
                    nowMono = nowMono,
                    nowWall = nowWall,
                    reason = "REPLACED",
                    gateOpen = gateOpen,
                    renderState = renderState,
                    packageId = packageId,
                )
            } else {
                null
            }
            surfaceSeq++
            surfaceAttached = true
            surfaceStartMonoNanos = nowMono
            surfaceStartWallMs = nowWall
            surfaceWidth = width
            surfaceHeight = height
            attachObj = buildJsonObject {
                put("event", "SURFACE_ATTACH")
                put("tsMs", nowWall)
                put("monoMs", Stage23bExperimentLogger.round3(nowMono / Stage23bExperimentLogger.NANOS_PER_MS))
                put("pid", Stage23bExperimentLogger.pidJson())
                put("sessionId", sessionId)
                put("source", source)
                put("surfaceSeq", surfaceSeq)
                put("startTsMs", nowWall)
                put("width", width)
                put("height", height)
                put("visible", Stage23bExperimentLogger.boolOrUnavailable(reportedVisible))
                put("gateOpen", gateOpen)
                put("renderState", renderState.name)
                put("packageId", Stage23bExperimentLogger.stringOrUnavailable(packageId))
                put("thread", Thread.currentThread().name)
            }
        }
        if (closedObj != null) {
            Stage23bExperimentLogger.emit(Stage23bExperimentLogger.TAG_EVENT, closedObj, logSink)
        }
        Stage23bExperimentLogger.emit(Stage23bExperimentLogger.TAG_EVENT, attachObj, logSink)
    }

    fun onSurfaceDetached(
        reason: String,
        gateOpen: Boolean,
        renderState: RenderState,
        packageId: String?,
    ) {
        if (!enabled) return
        val nowMono = clock.monotonicNanos()
        val nowWall = clock.currentTimeMillis()
        val obj = synchronized(lock) {
            if (!surfaceAttached) return
            buildSurfaceDetachObjectLocked(
                nowMono = nowMono,
                nowWall = nowWall,
                reason = reason,
                gateOpen = gateOpen,
                renderState = renderState,
                packageId = packageId,
            )
        }
        Stage23bExperimentLogger.emit(Stage23bExperimentLogger.TAG_EVENT, obj, logSink)
    }

    fun updateRenderActive(
        active: Boolean,
        framesRendered: Long,
        reason: String,
        gateOpen: Boolean,
        hasSurface: Boolean,
        renderState: RenderState,
        tier: TierProfile,
        packageId: String?,
    ) {
        if (!enabled) return
        val nowMono = clock.monotonicNanos()
        val nowWall = clock.currentTimeMillis()
        val obj = synchronized(lock) {
            if (active == renderActive) return
            if (active) {
                renderSeq++
                renderActive = true
                renderStartMonoNanos = nowMono
                renderStartWallMs = nowWall
                renderStartFrames = framesRendered
                lastSnapshotMonoNanos = nowMono
                buildJsonObject {
                    put("event", "RENDER_ACTIVE_START")
                    put("tsMs", nowWall)
                    put("monoMs", Stage23bExperimentLogger.round3(nowMono / Stage23bExperimentLogger.NANOS_PER_MS))
                    put("pid", Stage23bExperimentLogger.pidJson())
                    put("sessionId", sessionId)
                    put("source", source)
                    put("renderSeq", renderSeq)
                    put("startTsMs", nowWall)
                    put("framesRendered", framesRendered)
                    put("visible", Stage23bExperimentLogger.boolOrUnavailable(reportedVisible))
                    put("gateOpen", gateOpen)
                    put("hasSurface", hasSurface)
                    put("renderState", renderState.name)
                    put("tier", tier.name)
                    put("packageId", Stage23bExperimentLogger.stringOrUnavailable(packageId))
                    put("reason", reason)
                    put("thread", Thread.currentThread().name)
                }
            } else {
                val durationMs = Stage23bExperimentLogger.round3(
                    (nowMono - renderStartMonoNanos).coerceAtLeast(0L) / Stage23bExperimentLogger.NANOS_PER_MS,
                )
                val framesInSession = (framesRendered - renderStartFrames).coerceAtLeast(0L)
                val startTs = renderStartWallMs
                val activeSeq = renderSeq
                renderActive = false
                buildJsonObject {
                    put("event", "RENDER_ACTIVE_STOP")
                    put("tsMs", nowWall)
                    put("monoMs", Stage23bExperimentLogger.round3(nowMono / Stage23bExperimentLogger.NANOS_PER_MS))
                    put("pid", Stage23bExperimentLogger.pidJson())
                    put("sessionId", sessionId)
                    put("source", source)
                    put("renderSeq", activeSeq)
                    put("startTsMs", startTs)
                    put("endTsMs", nowWall)
                    put("durationMs", durationMs)
                    put("framesInSession", framesInSession)
                    put("framesRendered", framesRendered)
                    put("visible", Stage23bExperimentLogger.boolOrUnavailable(reportedVisible))
                    put("gateOpen", gateOpen)
                    put("hasSurface", hasSurface)
                    put("renderState", renderState.name)
                    put("tier", tier.name)
                    put("packageId", Stage23bExperimentLogger.stringOrUnavailable(packageId))
                    put("reason", reason)
                    put("thread", Thread.currentThread().name)
                }
            }
        }
        Stage23bExperimentLogger.emit(Stage23bExperimentLogger.TAG_EVENT, obj, logSink)
    }

    fun onHostDestroyed(reason: String) {
        if (!enabled) return
        val nowMono = clock.monotonicNanos()
        val nowWall = clock.currentTimeMillis()
        val events = ArrayList<JsonObject>(3)
        synchronized(lock) {
            if (visOpen) {
                val durationMs = Stage23bExperimentLogger.round3(
                    (nowMono - visStartMonoNanos).coerceAtLeast(0L) / Stage23bExperimentLogger.NANOS_PER_MS,
                )
                val startTs = visStartWallMs
                val seq = visSeq
                visOpen = false
                visLastClosedMonoNanos = nowMono
                reportedVisible = false
                events.add(
                    buildJsonObject {
                        put("event", "VISIBILITY_CHANGED")
                        put("tsMs", nowWall)
                        put("monoMs", Stage23bExperimentLogger.round3(nowMono / Stage23bExperimentLogger.NANOS_PER_MS))
                        put("pid", Stage23bExperimentLogger.pidJson())
                        put("sessionId", sessionId)
                        put("source", source)
                        put("visible", false)
                        put("changed", true)
                        put("visSeq", seq)
                        put("startTsMs", startTs)
                        put("endTsMs", nowWall)
                        put("durationMs", durationMs)
                        put("screenInteractive", Stage23bExperimentLogger.UNAVAILABLE)
                        put("surfaceValid", Stage23bExperimentLogger.UNAVAILABLE)
                        put("gateOpen", Stage23bExperimentLogger.UNAVAILABLE)
                        put("reason", reason)
                        put("thread", Thread.currentThread().name)
                    },
                )
            }
            if (engineGateOpen) {
                val durationMs = Stage23bExperimentLogger.round3(
                    (nowMono - engineGateStartMonoNanos).coerceAtLeast(0L) / Stage23bExperimentLogger.NANOS_PER_MS,
                )
                val startTs = engineGateStartWallMs
                val seq = engineGateSeq
                engineGateOpen = false
                engineGateLastClosedMonoNanos = nowMono
                events.add(
                    buildJsonObject {
                        put("event", "GATE_CLOSE")
                        put("gateLayer", "engine")
                        put("tsMs", nowWall)
                        put("monoMs", Stage23bExperimentLogger.round3(nowMono / Stage23bExperimentLogger.NANOS_PER_MS))
                        put("pid", Stage23bExperimentLogger.pidJson())
                        put("sessionId", sessionId)
                        put("source", source)
                        put("gateSeq", seq)
                        put("gateOpen", false)
                        put("startTsMs", startTs)
                        put("endTsMs", nowWall)
                        put("durationMs", durationMs)
                        put("visible", Stage23bExperimentLogger.boolOrUnavailable(reportedVisible))
                        put("screenInteractive", Stage23bExperimentLogger.UNAVAILABLE)
                        put("surfaceValid", Stage23bExperimentLogger.UNAVAILABLE)
                        put("reason", reason)
                        put("thread", Thread.currentThread().name)
                    },
                )
            }
            events.add(
                buildJsonObject {
                    put("event", reason)
                    put("tsMs", nowWall)
                    put("monoMs", Stage23bExperimentLogger.round3(nowMono / Stage23bExperimentLogger.NANOS_PER_MS))
                    put("pid", Stage23bExperimentLogger.pidJson())
                    put("sessionId", sessionId)
                    put("source", source)
                    put("visible", Stage23bExperimentLogger.boolOrUnavailable(reportedVisible))
                    put("thread", Thread.currentThread().name)
                },
            )
        }
        for (event in events) {
            Stage23bExperimentLogger.emit(Stage23bExperimentLogger.TAG_EVENT, event, logSink)
        }
    }

    fun onRenderThreadReleased(
        framesRendered: Long,
        gateOpen: Boolean,
        renderState: RenderState,
        tier: TierProfile,
        packageId: String?,
    ) {
        if (!enabled) return
        updateRenderActive(
            active = false,
            framesRendered = framesRendered,
            reason = "RELEASE",
            gateOpen = gateOpen,
            hasSurface = false,
            renderState = renderState,
            tier = tier,
            packageId = packageId,
        )
        onRenderThreadGateTransition(
            open = false,
            hasSurface = false,
            renderState = renderState,
            packageId = packageId,
            tier = tier,
            reason = "RELEASE",
        )
        onSurfaceDetached(
            reason = "RELEASE",
            gateOpen = gateOpen,
            renderState = renderState,
            packageId = packageId,
        )
    }

    fun maybeEmitPeriodicSnapshot(
        stats: FrameStats,
        thermalStatus: ThermalStatus,
        gateOpen: Boolean,
        hasSurface: Boolean,
        renderActive: Boolean,
    ) {
        if (!enabled || !renderActive) return
        val nowMono = clock.monotonicNanos()
        val nowWall = clock.currentTimeMillis()
        val seq: Long
        val visible: Boolean?
        synchronized(lock) {
            if (lastSnapshotMonoNanos == 0L) {
                lastSnapshotMonoNanos = nowMono
                return
            }
            if ((nowMono - lastSnapshotMonoNanos) < Stage23bExperimentLogger.SNAPSHOT_INTERVAL_NANOS) {
                return
            }
            lastSnapshotMonoNanos = nowMono
            snapshotSeq++
            seq = snapshotSeq
            visible = reportedVisible
        }

        val cpu = stats.cpuStats
        val gpu = stats.gpuStats
        val pacing = stats.pacingStats
        val hasFbo = stats.sceneWidth > 0 && stats.sceneHeight > 0

        val obj = buildJsonObject {
            put("tsMs", nowWall)
            put("monoMs", Stage23bExperimentLogger.round3(nowMono / Stage23bExperimentLogger.NANOS_PER_MS))
            put("pid", Stage23bExperimentLogger.pidJson())
            put("sessionId", sessionId)
            put("source", source)
            put("snapshotSeq", seq)
            put("windowModel", Stage23bExperimentLogger.WINDOW_MODEL)
            put("effectiveTier", stats.tier.name)
            put("governorReason", stats.governorReason?.takeIf { it.isNotBlank() } ?: "none")
            put("packageId", Stage23bExperimentLogger.stringOrUnavailable(stats.activePackageId))
            put("renderState", stats.state.name)
            put("hdrFormat", stats.hdrFormat.label)
            put("glRenderer", Stage23bExperimentLogger.stringOrUnavailable(stats.glRenderer))
            put(
                "fps",
                Stage23bExperimentLogger.roundedOrUnavailable(
                    stats.fps.toDouble().takeIf { it.isFinite() && it > 0.0 },
                    decimals = 2,
                ),
            )
            put(
                "frameMsEma",
                Stage23bExperimentLogger.roundedOrUnavailable(
                    stats.frameMs.toDouble().takeIf { it.isFinite() && it > 0.0 },
                    decimals = 3,
                ),
            )
            put("fboWidth", if (hasFbo) JsonPrimitive(stats.sceneWidth) else JsonPrimitive(Stage23bExperimentLogger.UNAVAILABLE))
            put("fboHeight", if (hasFbo) JsonPrimitive(stats.sceneHeight) else JsonPrimitive(Stage23bExperimentLogger.UNAVAILABLE))
            put(
                "fboDimensions",
                if (hasFbo) {
                    JsonPrimitive("${stats.sceneWidth}x${stats.sceneHeight}")
                } else {
                    JsonPrimitive(Stage23bExperimentLogger.UNAVAILABLE)
                },
            )
            put(
                "thermalStatus",
                if (thermalStatus == ThermalStatus.UNAVAILABLE) {
                    Stage23bExperimentLogger.UNAVAILABLE
                } else {
                    thermalStatus.label
                },
            )
            put(
                "displayRefreshHz",
                Stage23bExperimentLogger.roundedOrUnavailable(pacing.displayRefreshRateHz, decimals = 2),
            )
            put("displayRefreshFallback", pacing.displayRefreshRateFallback)
            put(
                "targetFps",
                Stage23bExperimentLogger.roundedOrUnavailable(pacing.targetFps, decimals = 2),
            )
            put(
                "targetIntervalMs",
                Stage23bExperimentLogger.roundedOrUnavailable(pacing.targetIntervalMs, decimals = 3),
            )
            put("visible", Stage23bExperimentLogger.boolOrUnavailable(visible))
            put("gateOpen", gateOpen)
            put("hasSurface", hasSurface)
            put("renderActive", renderActive)
            put("framesRendered", stats.framesRendered)
            put("programCompileCount", stats.programCompileCount)
            put("glErrorCount", stats.glErrorCount)
            putJsonObject("cpu") {
                put("phase", cpu.phase.name)
                put("warmupCompleted", cpu.warmupCompleted)
                put("warmupTarget", cpu.warmupTarget)
                put("rollingWindowCapacity", cpu.windowCapacity)
                put("sustainedSampleCount", cpu.sustainedSampleCount)
                put("elapsedSustainedMs", Stage23bExperimentLogger.roundedOrUnavailable(cpu.elapsedSustainedMs, decimals = 2))
                put("workP50Ms", Stage23bExperimentLogger.roundedOrUnavailable(cpu.p50Ms, decimals = 3))
                put("workP95Ms", Stage23bExperimentLogger.roundedOrUnavailable(cpu.p95Ms, decimals = 3))
                put("workP99Ms", Stage23bExperimentLogger.roundedOrUnavailable(cpu.p99Ms, decimals = 3))
                put("frameAndSwapEmaMs", Stage23bExperimentLogger.roundedOrUnavailable(cpu.emaFrameAndSwapMs, decimals = 3))
                put("invalidFrameCount", cpu.invalidFrameCount)
            }
            putJsonObject("gpu") {
                put("supported", gpu.supported)
                put("extensionAdvertised", gpu.extensionAdvertised)
                put("unavailableReason", gpu.unavailableReason?.takeIf { it.isNotBlank() } ?: "none")
                put("scene", buildGpuPassSnapshot(gpu.scene))
                put("bloom", buildGpuPassSnapshot(gpu.bloom))
                put("composite", buildGpuPassSnapshot(gpu.composite))
                put("disjointEventsCount", gpu.disjointEventsCount)
                put("skippedRingFullQueries", gpu.totalSkippedRingFullCount)
                put("invalidResultCount", gpu.totalInvalidResultCount)
            }
            putJsonObject("pacing") {
                put("measurementSource", pacing.source.name)
                put("actualPresentationSupported", pacing.actualPresentationSupported)
                put(
                    "actualPresentationIntervalP50Ms",
                    Stage23bExperimentLogger.roundedOrUnavailable(pacing.actualIntervalP50Ms, decimals = 3),
                )
                put(
                    "actualPresentationIntervalP95Ms",
                    Stage23bExperimentLogger.roundedOrUnavailable(pacing.actualIntervalP95Ms, decimals = 3),
                )
                put(
                    "proxyIntervalP50Ms",
                    Stage23bExperimentLogger.roundedOrUnavailable(pacing.proxyIntervalP50Ms, decimals = 3),
                )
                put(
                    "proxyIntervalP95Ms",
                    Stage23bExperimentLogger.roundedOrUnavailable(pacing.proxyIntervalP95Ms, decimals = 3),
                )
                put(
                    "swapDurationP50Ms",
                    Stage23bExperimentLogger.roundedOrUnavailable(pacing.swapDurationP50Ms, decimals = 3),
                )
                put(
                    "swapDurationP95Ms",
                    Stage23bExperimentLogger.roundedOrUnavailable(pacing.swapDurationP95Ms, decimals = 3),
                )
                put("intervalSampleCount", pacing.intervalSampleCount)
                put("delayedFrameEstimateCount", pacing.delayedFrameEstimateCount)
                put(
                    "delayedFrameEstimatePercent",
                    Stage23bExperimentLogger.roundedOrUnavailable(pacing.delayedFrameEstimatePercent, decimals = 2),
                )
                put("invalidTimestampCount", pacing.invalidTimestampCount)
            }
        }
        Stage23bExperimentLogger.emit(Stage23bExperimentLogger.TAG_SNAPSHOT, obj, logSink)
    }

    private fun buildSurfaceDetachObjectLocked(
        nowMono: Long,
        nowWall: Long,
        reason: String,
        gateOpen: Boolean,
        renderState: RenderState,
        packageId: String?,
    ): JsonObject {
        val durationMs = Stage23bExperimentLogger.round3(
            (nowMono - surfaceStartMonoNanos).coerceAtLeast(0L) / Stage23bExperimentLogger.NANOS_PER_MS,
        )
        val startTs = surfaceStartWallMs
        val width = surfaceWidth
        val height = surfaceHeight
        val seq = surfaceSeq
        surfaceAttached = false
        surfaceWidth = 0
        surfaceHeight = 0
        return buildJsonObject {
            put("event", "SURFACE_DETACH")
            put("tsMs", nowWall)
            put("monoMs", Stage23bExperimentLogger.round3(nowMono / Stage23bExperimentLogger.NANOS_PER_MS))
            put("pid", Stage23bExperimentLogger.pidJson())
            put("sessionId", sessionId)
            put("source", source)
            put("surfaceSeq", seq)
            put("startTsMs", startTs)
            put("endTsMs", nowWall)
            put("durationMs", durationMs)
            put("width", width)
            put("height", height)
            put("visible", Stage23bExperimentLogger.boolOrUnavailable(reportedVisible))
            put("gateOpen", gateOpen)
            put("renderState", renderState.name)
            put("packageId", Stage23bExperimentLogger.stringOrUnavailable(packageId))
            put("reason", reason)
            put("thread", Thread.currentThread().name)
        }
    }

    private fun buildGpuPassSnapshot(pass: GpuPassStats): JsonObject {
        val isMeasured = pass.state == GpuPassState.MEASURED
        val sampleCount = if (pass.state == GpuPassState.SKIPPED) 0 else pass.sampleCount
        return buildJsonObject {
            put("state", pass.state.name)
            put(
                "p50Ms",
                if (isMeasured) {
                    Stage23bExperimentLogger.roundedOrUnavailable(pass.p50Ms, decimals = 3)
                } else {
                    JsonPrimitive(Stage23bExperimentLogger.UNAVAILABLE)
                },
            )
            put(
                "p95Ms",
                if (isMeasured) {
                    Stage23bExperimentLogger.roundedOrUnavailable(pass.p95Ms, decimals = 3)
                } else {
                    JsonPrimitive(Stage23bExperimentLogger.UNAVAILABLE)
                },
            )
            put("sampleCount", sampleCount)
        }
    }
}
