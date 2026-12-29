package com.izakfoster.vitro.ui.studio

import com.izakfoster.vitro.gl.CpuFrameStatsSnapshot
import com.izakfoster.vitro.gl.FramePacingSnapshot
import com.izakfoster.vitro.gl.FrameStats
import com.izakfoster.vitro.gl.GpuPass
import com.izakfoster.vitro.gl.GpuPassState
import com.izakfoster.vitro.gl.GpuPassStats
import com.izakfoster.vitro.gl.GpuTimingSnapshot
import com.izakfoster.vitro.gl.HdrFormat
import com.izakfoster.vitro.gl.MeasurementPhase
import com.izakfoster.vitro.gl.PacingMeasurementSource
import com.izakfoster.vitro.gl.RenderState
import com.izakfoster.vitro.gl.TierProfile
import com.izakfoster.vitro.signals.ThermalStatus
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticsLogFormatterTest {

    @Test
    fun formatsCompleteSustainedSnapshotAsValidStructuredJson() {
        val stats = FrameStats(
            fps = 59.8f,
            frameMs = 16.5f,
            tier = TierProfile.ULTRA,
            hdrFormat = HdrFormat.RGBA16F,
            state = RenderState.OK,
            sceneWidth = 1080,
            sceneHeight = 2400,
            glRenderer = "Adreno (TM) 750",
            glVendor = "Qualcomm",
            glVersion = "OpenGL ES 3.2 V@0746.0",
            activePackageId = "aether-bloom",
            cpuStats = CpuFrameStatsSnapshot(
                phase = MeasurementPhase.SUSTAINED_MEASUREMENT,
                warmupCompleted = 60,
                warmupTarget = 60,
                windowCapacity = 300,
                sustainedSampleCount = 300,
                p50Ms = 1.85,
                p95Ms = 2.91,
                p99Ms = 3.74,
                emaFrameAndSwapMs = 16.5,
                invalidFrameCount = 1L,
                elapsedSustainedMs = 5000.5,
            ),
            gpuStats = GpuTimingSnapshot(
                extensionAdvertised = true,
                supported = true,
                counterBits = 64,
                unavailableReason = null,
                scene = GpuPassStats(GpuPass.SCENE, GpuPassState.MEASURED, p50Ms = 7.12, p95Ms = 8.45, sampleCount = 298),
                bloom = GpuPassStats(GpuPass.BLOOM, GpuPassState.MEASURED, p50Ms = 1.23, p95Ms = 1.67, sampleCount = 298),
                composite = GpuPassStats(GpuPass.COMPOSITE, GpuPassState.MEASURED, p50Ms = 0.65, p95Ms = 0.92, sampleCount = 298),
                disjointEventsCount = 0L,
                totalDisjointInvalidatedCount = 0L,
                totalSkippedRingFullCount = 2L,
                totalInvalidResultCount = 0L,
            ),
            pacingStats = FramePacingSnapshot(
                source = PacingMeasurementSource.RENDER_LOOP_SWAP_PROXY,
                actualPresentationSupported = false,
                proxyIntervalP50Ms = 16.67,
                proxyIntervalP95Ms = 17.42,
                swapDurationP50Ms = 12.11,
                swapDurationP95Ms = 13.88,
                targetFps = 60.0,
                targetIntervalMs = 16.6667,
                intervalSampleCount = 300,
                delayedFrameEstimateCount = 3,
                delayedFrameEstimatePercent = 1.0,
                invalidTimestampCount = 0L,
            ),
        )

        val jsonText = DiagnosticsLogFormatter.formatJson(
            stats = stats,
            effectiveTier = TierProfile.ULTRA,
            governorReason = null,
            thermalStatus = ThermalStatus.LIGHT,
            deviceInfo = DiagnosticsDeviceInfo(
                deviceModel = "Google Pixel 9",
                androidVersion = "15",
                apiLevel = 35,
            ),
        )

        val root = Json.parseToJsonElement(jsonText).jsonObject
        assertEquals("aether-bloom", root["packageId"]!!.jsonPrimitive.content)
        assertEquals("Google Pixel 9", root["device"]!!.jsonObject["model"]!!.jsonPrimitive.content)
        assertEquals("Android 15 (API 35)", root["device"]!!.jsonObject["androidVersion"]!!.jsonPrimitive.content)
        assertEquals("Qualcomm", root["gl"]!!.jsonObject["vendor"]!!.jsonPrimitive.content)
        assertEquals("Adreno (TM) 750", root["gl"]!!.jsonObject["renderer"]!!.jsonPrimitive.content)
        assertEquals("RGBA16F", root["gl"]!!.jsonObject["hdrFormat"]!!.jsonPrimitive.content)
        assertEquals("1080x2400", root["session"]!!.jsonObject["sceneResolution"]!!.jsonPrimitive.content)
        assertEquals("Light", root["thermal"]!!.jsonObject["status"]!!.jsonPrimitive.content)

        val cpu = root["cpu"]!!.jsonObject
        assertEquals("SUSTAINED_MEASUREMENT", cpu["phase"]!!.jsonPrimitive.content)
        assertEquals(1.85, cpu["workP50Ms"]!!.jsonPrimitive.double, 1e-6)
        assertEquals(2.91, cpu["workP95Ms"]!!.jsonPrimitive.double, 1e-6)
        assertEquals(3.74, cpu["workP99Ms"]!!.jsonPrimitive.double, 1e-6)
        assertEquals(300, cpu["rollingWindowSize"]!!.jsonPrimitive.int)

        val gpu = root["gpu"]!!.jsonObject
        assertTrue(gpu["supported"]!!.jsonPrimitive.boolean)
        assertEquals(7.12, gpu["scene"]!!.jsonObject["p50Ms"]!!.jsonPrimitive.double, 1e-6)
        assertEquals(1.23, gpu["bloom"]!!.jsonObject["p50Ms"]!!.jsonPrimitive.double, 1e-6)
        assertEquals(0.65, gpu["composite"]!!.jsonObject["p50Ms"]!!.jsonPrimitive.double, 1e-6)

        val pacing = root["framePacing"]!!.jsonObject
        assertFalse(pacing["isActualPresentationMeasurement"]!!.jsonPrimitive.boolean)
        assertEquals(JsonNull, pacing["actualPresentationIntervalP50Ms"])
        assertEquals(16.67, pacing["proxyRenderLoopIntervalP50Ms"]!!.jsonPrimitive.double, 1e-6)
        assertEquals(3, pacing["delayedFrameEstimateCount"]!!.jsonPrimitive.int)
    }

    @Test
    fun missingValuesAreExplicitlyEmittedAsNullOrNA() {
        val jsonText = DiagnosticsLogFormatter.formatJson(
            stats = FrameStats(),
            effectiveTier = TierProfile.BALANCED,
            governorReason = null,
            thermalStatus = ThermalStatus.UNAVAILABLE,
            deviceInfo = DiagnosticsDeviceInfo(deviceModel = null, androidVersion = null, apiLevel = null),
        )

        val root = Json.parseToJsonElement(jsonText).jsonObject
        assertEquals("N/A", root["device"]!!.jsonObject["model"]!!.jsonPrimitive.content)
        assertEquals("N/A", root["device"]!!.jsonObject["androidVersion"]!!.jsonPrimitive.content)
        assertEquals("N/A", root["gl"]!!.jsonObject["vendor"]!!.jsonPrimitive.content)
        assertEquals("N/A", root["gl"]!!.jsonObject["renderer"]!!.jsonPrimitive.content)
        assertEquals("N/A", root["session"]!!.jsonObject["sceneResolution"]!!.jsonPrimitive.content)
        assertEquals(JsonNull, root["session"]!!.jsonObject["elapsedSustainedMs"])
        assertEquals("N/A", root["thermal"]!!.jsonObject["status"]!!.jsonPrimitive.content)
        assertEquals(JsonNull, root["cpu"]!!.jsonObject["workP50Ms"])
        assertEquals(JsonNull, root["gpu"]!!.jsonObject["scene"]!!.jsonObject["p50Ms"])
        assertEquals("Not probed", root["gpu"]!!.jsonObject["unavailableReason"]!!.jsonPrimitive.content)
        assertEquals(JsonNull, root["framePacing"]!!.jsonObject["proxyRenderLoopIntervalP50Ms"])
    }
}
