package com.izakfoster.vitro.debug

import com.izakfoster.vitro.core.Clock
import com.izakfoster.vitro.gl.CpuFrameStatsSnapshot
import com.izakfoster.vitro.gl.FramePacingSnapshot
import com.izakfoster.vitro.gl.FrameStats
import com.izakfoster.vitro.gl.GpuPass
import com.izakfoster.vitro.gl.GpuPassState
import com.izakfoster.vitro.gl.GpuPassStats
import com.izakfoster.vitro.gl.GpuTimingSnapshot
import com.izakfoster.vitro.gl.MeasurementPhase
import com.izakfoster.vitro.gl.RenderState
import com.izakfoster.vitro.gl.TierProfile
import com.izakfoster.vitro.signals.ThermalStatus
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Stage23bExperimentLoggerTest {

    private class FakeClock(
        var monoNanos: Long = 1_000_000_000L,
        var wallMs: Long = 1_700_000_000_000L,
    ) : Clock {
        override fun monotonicNanos(): Long = monoNanos
        override fun currentTimeMillis(): Long = wallMs

        fun advanceMs(ms: Long) {
            monoNanos += ms * 1_000_000L
            wallMs += ms
        }
    }

    private data class CapturedLog(val tag: String, val json: JsonObject)

    private fun recorder(): Pair<MutableList<CapturedLog>, (String, String) -> Unit> {
        val list = mutableListOf<CapturedLog>()
        val sink: (String, String) -> Unit = { tag, msg ->
            list.add(CapturedLog(tag, Json.parseToJsonElement(msg).jsonObject))
        }
        return list to sink
    }

    @Test
    fun compileEvents_recordMonotonicDuration_initialVsSubsequent_andFailureStage() {
        val clock = FakeClock()
        val (logs, sink) = recorder()
        val tracker = Stage23bLifecycleTracker(
            sessionId = "Live-e1-s1",
            source = "Live",
            clock = clock,
            enabled = true,
            logSink = sink,
        )
        tracker.updateReportedVisibility(true)

        val ctx1 = tracker.nextCompileContext(packageId = "pkg-alpha", contextGeneration = 1, gateOpen = true)
        assertEquals("INITIAL", ctx1.compileKind)
        assertEquals(1, ctx1.compileSeq)
        val start1 = Stage23bExperimentLogger.logCompileStart(ctx1, clock = clock, enabled = true, logSink = sink)
        clock.advanceMs(42)
        Stage23bExperimentLogger.logCompileEnd(ctx1, start1, success = true, clock = clock, enabled = true, logSink = sink)

        val ctx2 = tracker.nextCompileContext(packageId = null, contextGeneration = 1, gateOpen = false)
        assertEquals("SUBSEQUENT", ctx2.compileKind)
        assertEquals(2, ctx2.compileSeq)
        val start2 = Stage23bExperimentLogger.logCompileStart(ctx2, clock = clock, enabled = true, logSink = sink)
        clock.advanceMs(15)
        Stage23bExperimentLogger.logCompileEnd(
            ctx2,
            start2,
            success = false,
            errorStage = "FRAGMENT",
            clock = clock,
            enabled = true,
            logSink = sink,
        )

        assertEquals(4, logs.size)
        assertTrue(logs.all { it.tag == Stage23bExperimentLogger.TAG_EVENT })

        assertEquals("COMPILE_START", logs[0].json["event"]!!.jsonPrimitive.content)
        assertEquals("INITIAL", logs[0].json["compileKind"]!!.jsonPrimitive.content)
        assertEquals("pkg-alpha", logs[0].json["packageId"]!!.jsonPrimitive.content)
        assertTrue(logs[0].json["visible"]!!.jsonPrimitive.boolean)
        assertTrue(logs[0].json["gateOpen"]!!.jsonPrimitive.boolean)
        assertEquals("Live-e1-s1", logs[0].json["sessionId"]!!.jsonPrimitive.content)

        assertEquals("COMPILE_END", logs[1].json["event"]!!.jsonPrimitive.content)
        assertEquals("SUCCESS", logs[1].json["outcome"]!!.jsonPrimitive.content)
        assertEquals(42.0, logs[1].json["durationMs"]!!.jsonPrimitive.double, 0.001)
        assertEquals(42_000_000L, logs[1].json["durationNs"]!!.jsonPrimitive.long)

        assertEquals("COMPILE_START", logs[2].json["event"]!!.jsonPrimitive.content)
        assertEquals("SUBSEQUENT", logs[2].json["compileKind"]!!.jsonPrimitive.content)
        assertEquals("unavailable", logs[2].json["packageId"]!!.jsonPrimitive.content)
        assertFalse(logs[2].json["gateOpen"]!!.jsonPrimitive.boolean)

        assertEquals("COMPILE_FAILURE", logs[3].json["event"]!!.jsonPrimitive.content)
        assertEquals("FAILURE", logs[3].json["outcome"]!!.jsonPrimitive.content)
        assertEquals("FRAGMENT", logs[3].json["errorStage"]!!.jsonPrimitive.content)
        assertEquals(15.0, logs[3].json["durationMs"]!!.jsonPrimitive.double, 0.001)
    }

    @Test
    fun lifecycleSessions_trackDistinctDurations_andCloseOnTeardown() {
        val clock = FakeClock()
        val (logs, sink) = recorder()
        val tracker = Stage23bLifecycleTracker(
            sessionId = "Live-e2-s2",
            source = "Live",
            clock = clock,
            enabled = true,
            logSink = sink,
        )

        tracker.onVisibilityChanged(true, screenInteractive = true, surfaceValid = true, gateOpen = false)
        clock.advanceMs(100)
        tracker.onEngineGateTransition(true, visible = true, screenInteractive = true, surfaceValid = true)
        tracker.onSurfaceAttached(1080, 2400, gateOpen = true, renderState = RenderState.OK, packageId = "pkg-a")
        tracker.onRenderThreadGateTransition(true, hasSurface = true, renderState = RenderState.OK, packageId = "pkg-a", tier = TierProfile.BALANCED)
        tracker.updateRenderActive(
            active = true,
            framesRendered = 10L,
            reason = "GATE_OPEN",
            gateOpen = true,
            hasSurface = true,
            renderState = RenderState.OK,
            tier = TierProfile.BALANCED,
            packageId = "pkg-a",
        )

        clock.advanceMs(2500)
        tracker.updateRenderActive(
            active = false,
            framesRendered = 160L,
            reason = "GATE_CLOSE",
            gateOpen = false,
            hasSurface = true,
            renderState = RenderState.OK,
            tier = TierProfile.BALANCED,
            packageId = "pkg-a",
        )
        tracker.onRenderThreadGateTransition(false, hasSurface = true, renderState = RenderState.OK, packageId = "pkg-a", tier = TierProfile.BALANCED)
        tracker.onEngineGateTransition(false, visible = false, screenInteractive = true, surfaceValid = true)
        tracker.onVisibilityChanged(false, screenInteractive = true, surfaceValid = true, gateOpen = false)
        tracker.onSurfaceDetached("SURFACE_DETACH", gateOpen = false, renderState = RenderState.OK, packageId = "pkg-a")

        // Reopen visibility and engine gate, then destroy to verify teardown closes open intervals.
        clock.advanceMs(400)
        tracker.onVisibilityChanged(true, screenInteractive = true, surfaceValid = true, gateOpen = true)
        tracker.onEngineGateTransition(true, visible = true, screenInteractive = true, surfaceValid = true)
        clock.advanceMs(300)
        tracker.onHostDestroyed("ENGINE_DESTROY")

        val byEvent = logs.groupBy { it.json["event"]!!.jsonPrimitive.content }
        val renderStop = byEvent["RENDER_ACTIVE_STOP"]!!.single().json
        assertEquals(2500.0, renderStop["durationMs"]!!.jsonPrimitive.double, 0.001)
        assertEquals(150L, renderStop["framesInSession"]!!.jsonPrimitive.long)

        val surfaceDetach = byEvent["SURFACE_DETACH"]!!.single().json
        assertEquals(2500.0, surfaceDetach["durationMs"]!!.jsonPrimitive.double, 0.001)
        assertEquals(1080, surfaceDetach["width"]!!.jsonPrimitive.int)
        assertEquals(2400, surfaceDetach["height"]!!.jsonPrimitive.int)

        val rtGateClose = byEvent["RENDER_GATE_CLOSE"]!!.single().json
        assertEquals(2500.0, rtGateClose["durationMs"]!!.jsonPrimitive.double, 0.001)

        val visChanges = byEvent["VISIBILITY_CHANGED"]!!
        assertEquals(4, visChanges.size)
        assertEquals(2600.0, visChanges[1].json["durationMs"]!!.jsonPrimitive.double, 0.001)
        assertEquals(400.0, visChanges[2].json["hiddenDurationMs"]!!.jsonPrimitive.double, 0.001)
        assertEquals(300.0, visChanges[3].json["durationMs"]!!.jsonPrimitive.double, 0.001)
        assertEquals("ENGINE_DESTROY", visChanges[3].json["reason"]!!.jsonPrimitive.content)

        val gateCloses = byEvent["GATE_CLOSE"]!!
        assertEquals(2, gateCloses.size)
        assertEquals(2500.0, gateCloses[0].json["durationMs"]!!.jsonPrimitive.double, 0.001)
        assertEquals(300.0, gateCloses[1].json["durationMs"]!!.jsonPrimitive.double, 0.001)
        assertEquals("ENGINE_DESTROY", gateCloses[1].json["reason"]!!.jsonPrimitive.content)
        assertTrue(byEvent.containsKey("ENGINE_DESTROY"))
    }

    @Test
    fun periodicSnapshots_throttleTo5s_suppressWhenInactive_andEmitUnavailable() {
        val clock = FakeClock()
        val (logs, sink) = recorder()
        val tracker = Stage23bLifecycleTracker(
            sessionId = "Studio-s1",
            source = "Studio",
            clock = clock,
            enabled = true,
            logSink = sink,
        )
        tracker.updateReportedVisibility(true)
        tracker.updateRenderActive(
            active = true,
            framesRendered = 0L,
            reason = "GATE_OPEN",
            gateOpen = true,
            hasSurface = true,
            renderState = RenderState.OK,
            tier = TierProfile.ULTRA,
            packageId = "pkg-z",
        )
        logs.clear()

        val sparseStats = FrameStats(
            fps = 0f,
            frameMs = 0f,
            tier = TierProfile.ULTRA,
            state = RenderState.OK,
            sceneWidth = 0,
            sceneHeight = 0,
            activePackageId = null,
            cpuStats = CpuFrameStatsSnapshot(phase = MeasurementPhase.WARMING_UP),
            gpuStats = GpuTimingSnapshot(
                extensionAdvertised = false,
                supported = false,
                unavailableReason = "Not supported",
                scene = GpuPassStats(GpuPass.SCENE, state = GpuPassState.UNAVAILABLE),
                bloom = GpuPassStats(GpuPass.BLOOM, state = GpuPassState.SKIPPED),
                composite = GpuPassStats(GpuPass.COMPOSITE, state = GpuPassState.NO_SAMPLES),
            ),
            pacingStats = FramePacingSnapshot(
                displayRefreshRateHz = 120.0,
                displayRefreshRateFallback = false,
                targetFps = 60.0,
                targetIntervalMs = 16.667,
            ),
        )

        // Under 5s -> suppressed.
        clock.advanceMs(4999)
        tracker.maybeEmitPeriodicSnapshot(sparseStats, ThermalStatus.UNAVAILABLE, true, true, true)
        assertTrue(logs.isEmpty())

        // Inactive -> suppressed even after 10s.
        clock.advanceMs(10_000)
        tracker.maybeEmitPeriodicSnapshot(sparseStats, ThermalStatus.UNAVAILABLE, false, true, false)
        assertTrue(logs.isEmpty())

        // Active at >=5s -> emits snapshot with explicit "unavailable" values.
        tracker.maybeEmitPeriodicSnapshot(sparseStats, ThermalStatus.UNAVAILABLE, true, true, true)
        assertEquals(1, logs.size)
        val snap = logs[0]
        assertEquals(Stage23bExperimentLogger.TAG_SNAPSHOT, snap.tag)
        assertEquals("Studio", snap.json["source"]!!.jsonPrimitive.content)
        assertEquals("Studio-s1", snap.json["sessionId"]!!.jsonPrimitive.content)
        assertEquals(Stage23bExperimentLogger.WINDOW_MODEL, snap.json["windowModel"]!!.jsonPrimitive.content)
        assertEquals("ULTRA", snap.json["effectiveTier"]!!.jsonPrimitive.content)
        assertEquals("unavailable", snap.json["fps"]!!.jsonPrimitive.content)
        assertEquals("unavailable", snap.json["frameMsEma"]!!.jsonPrimitive.content)
        assertEquals("unavailable", snap.json["fboDimensions"]!!.jsonPrimitive.content)
        assertEquals("unavailable", snap.json["thermalStatus"]!!.jsonPrimitive.content)
        assertEquals("unavailable", snap.json["packageId"]!!.jsonPrimitive.content)
        assertEquals(120.0, snap.json["displayRefreshHz"]!!.jsonPrimitive.double, 0.01)
        assertEquals(
            "unavailable",
            snap.json["cpu"]!!.jsonObject["workP50Ms"]!!.jsonPrimitive.content,
        )
        assertEquals(
            "unavailable",
            snap.json["gpu"]!!.jsonObject["scene"]!!.jsonObject["p50Ms"]!!.jsonPrimitive.content,
        )
        assertEquals(
            "unavailable",
            snap.json["pacing"]!!.jsonObject["actualPresentationIntervalP50Ms"]!!.jsonPrimitive.content,
        )

        // Immediately afterwards -> throttled again.
        clock.advanceMs(1000)
        tracker.maybeEmitPeriodicSnapshot(sparseStats, ThermalStatus.LIGHT, true, true, true)
        assertEquals(1, logs.size)
    }

    @Test
    fun disabledFlag_emitsZeroLogs() {
        val clock = FakeClock()
        val (logs, sink) = recorder()
        val tracker = Stage23bLifecycleTracker(
            sessionId = "Live-off",
            source = "Live",
            clock = clock,
            enabled = false,
            logSink = sink,
        )
        val ctx = tracker.nextCompileContext("pkg-x", 1, true)
        val start = Stage23bExperimentLogger.logCompileStart(ctx, clock = clock, enabled = false, logSink = sink)
        Stage23bExperimentLogger.logCompileEnd(ctx, start, success = true, clock = clock, enabled = false, logSink = sink)
        tracker.onVisibilityChanged(true, true, true, true)
        tracker.onEngineGateTransition(true, true, true, true)
        tracker.onSurfaceAttached(100, 100, true, RenderState.OK, "pkg-x")
        tracker.onRenderThreadGateTransition(true, true, RenderState.OK, "pkg-x", TierProfile.BALANCED)
        tracker.updateRenderActive(true, 0L, "TEST", true, true, RenderState.OK, TierProfile.BALANCED, "pkg-x")
        clock.advanceMs(10_000)
        tracker.maybeEmitPeriodicSnapshot(FrameStats(), ThermalStatus.LIGHT, true, true, true)
        tracker.onHostDestroyed("ENGINE_DESTROY")
        assertTrue(logs.isEmpty())
    }
}
