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
        assertEquals("ULTRA", root["session"]!!.jsonObject["activeTier"]!!.jsonPrimitive.content)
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
        assertEquals(20, gpu["minSustainedSamples"]!!.jsonPrimitive.int)
        assertEquals(7.12, gpu["scene"]!!.jsonObject["p50Ms"]!!.jsonPrimitive.double, 1e-6)
        assertEquals(1.23, gpu["bloom"]!!.jsonObject["p50Ms"]!!.jsonPrimitive.double, 1e-6)
        assertEquals(0.65, gpu["composite"]!!.jsonObject["p50Ms"]!!.jsonPrimitive.double, 1e-6)

        val pacing = root["framePacing"]!!.jsonObject
        assertFalse(pacing["isActualPresentationMeasurement"]!!.jsonPrimitive.boolean)
        assertEquals(JsonNull, pacing["actualPresentationIntervalP50Ms"])
        assertEquals(16.67, pacing["proxyRenderLoopIntervalP50Ms"]!!.jsonPrimitive.double, 1e-6)
        assertEquals(3, pacing["delayedFrameEstimateCount"]!!.jsonPrimitive.int)
        assertEquals(60.0, pacing["displayRefreshRateHz"]!!.jsonPrimitive.double, 1e-6)
    }

    @Test
    fun missingValuesAreExplicitlyEmittedAsNullOrNA() {
        val jsonText = DiagnosticsLogFormatter.formatJson(
            stats = FrameStats(),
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

    @Test
    fun skippedAndInsufficientGpuPassesAlwaysExportNullPercentilesInJsonAndHud() {
        val skippedBloom = GpuPassStats(
            pass = GpuPass.BLOOM,
            state = GpuPassState.SKIPPED,
            p50Ms = 1.25, // Even if a caller passed stale values, formatter must enforce null for SKIPPED.
            p95Ms = 2.50,
            sampleCount = 0,
            skippedDisabledFrames = 14L,
        )
        val insufficientScene = GpuPassStats(
            pass = GpuPass.SCENE,
            state = GpuPassState.INSUFFICIENT_SAMPLES,
            p50Ms = 5.0,
            p95Ms = 6.0,
            sampleCount = 19,
        )
        val stats = FrameStats(
            gpuStats = GpuTimingSnapshot(
                extensionAdvertised = true,
                supported = true,
                counterBits = 64,
                unavailableReason = null,
                minSustainedSamples = 20,
                scene = insufficientScene,
                bloom = skippedBloom,
                composite = GpuPassStats(GpuPass.COMPOSITE, GpuPassState.NO_SAMPLES),
            ),
        )

        val jsonText = DiagnosticsLogFormatter.formatJson(
            stats = stats,
            thermalStatus = ThermalStatus.NONE,
            deviceInfo = DiagnosticsDeviceInfo("Pixel", "15", 35),
        )
        val gpu = Json.parseToJsonElement(jsonText).jsonObject["gpu"]!!.jsonObject

        val bloomJson = gpu["bloom"]!!.jsonObject
        assertEquals("SKIPPED", bloomJson["state"]!!.jsonPrimitive.content)
        assertEquals(JsonNull, bloomJson["p50Ms"])
        assertEquals(JsonNull, bloomJson["p95Ms"])
        assertEquals(0, bloomJson["sampleCount"]!!.jsonPrimitive.int)

        val sceneJson = gpu["scene"]!!.jsonObject
        assertEquals("INSUFFICIENT_SAMPLES", sceneJson["state"]!!.jsonPrimitive.content)
        assertEquals(JsonNull, sceneJson["p50Ms"])
        assertEquals(JsonNull, sceneJson["p95Ms"])
        assertEquals(19, sceneJson["sampleCount"]!!.jsonPrimitive.int)

        assertEquals("Skipped (disabled)", formatGpuPass(skippedBloom, minSustainedSamples = 20))
        assertEquals("N/A (19/20)", formatGpuPass(insufficientScene, minSustainedSamples = 20))
        assertEquals("N/A (0/20)", formatGpuPass(stats.gpuStats.composite, minSustainedSamples = 20))
    }

    @Test
    fun hudAndJsonAgreeOnNullCpuEmaEvenWhenLegacyFrameMsIsNonZero() {
        val stats = FrameStats(
            framesRendered = 120L,
            frameMs = 16.6f,
            cpuStats = CpuFrameStatsSnapshot(
                phase = MeasurementPhase.INSUFFICIENT_DATA,
                emaFrameAndSwapMs = null,
            ),
        )

        assertEquals("N/A", formatCpuFrameAndSwapEma(stats.cpuStats))

        val jsonText = DiagnosticsLogFormatter.formatJson(
            stats = stats,
            thermalStatus = ThermalStatus.NONE,
            deviceInfo = DiagnosticsDeviceInfo("Pixel", "15", 35),
        )
        val cpuJson = Json.parseToJsonElement(jsonText).jsonObject["cpu"]!!.jsonObject
        assertEquals(JsonNull, cpuJson["frameAndSwapEmaMs"])
    }

    @Test
    fun exportedJsonUsesCoherentTierGovernorReasonAndResolutionFromSingleFrameStatsSnapshot() {
        val stats = FrameStats(
            tier = TierProfile.BATTERY,
            governorReason = "Thermal",
            sceneWidth = 594,
            sceneHeight = 1320,
            pacingStats = FramePacingSnapshot(
                displayRefreshRateHz = 120.0,
                displayRefreshRateFallback = false,
                targetFps = 30.0,
                targetIntervalMs = 1000.0 / 30.0,
            ),
        )

        val jsonText = DiagnosticsLogFormatter.formatJson(
            stats = stats,
            thermalStatus = ThermalStatus.SEVERE,
            deviceInfo = DiagnosticsDeviceInfo("Pixel", "15", 35),
        )
        val root = Json.parseToJsonElement(jsonText).jsonObject
        val session = root["session"]!!.jsonObject
        assertEquals("BATTERY", session["activeTier"]!!.jsonPrimitive.content)
        assertEquals("Thermal", session["governorReason"]!!.jsonPrimitive.content)
        assertEquals("594x1320", session["sceneResolution"]!!.jsonPrimitive.content)

        val pacing = root["framePacing"]!!.jsonObject
        assertEquals(120.0, pacing["displayRefreshRateHz"]!!.jsonPrimitive.double, 1e-6)
        assertFalse(pacing["displayRefreshRateFallback"]!!.jsonPrimitive.boolean)
        assertEquals("120.0 Hz", formatDisplayRefreshRate(stats.pacingStats))
        assertEquals("Battery (Thermal)", formatTierSummary(stats.tier, stats.governorReason))
    }

    @Test
    fun exportedJsonSeparatesWarmupSustainedAndLifetimeGpuCountersAndEscapesSpecialCharacters() {
        val stats = FrameStats(
            glVendor = "Vendor \"Quoted\" \\ Line\nTwo",
            glRenderer = "Adreno \"750\"\tRev\\2",
            glVersion = "OpenGL ES 3.2\nBuild \"1\"",
            gpuStats = GpuTimingSnapshot(
                extensionAdvertised = true,
                supported = true,
                counterBits = 64,
                unavailableReason = null,
                disjointEventsCount = 1L,
                totalDisjointInvalidatedCount = 2L,
                totalSkippedRingFullCount = 3L,
                totalInvalidResultCount = 4L,
                warmupDisjointEventsCount = 5L,
                totalWarmupDisjointInvalidatedCount = 6L,
                totalWarmupSkippedRingFullCount = 7L,
                totalWarmupInvalidResultCount = 8L,
                lifetimeDisjointEventsCount = 9L,
                bloom = GpuPassStats(
                    pass = GpuPass.BLOOM,
                    state = GpuPassState.SKIPPED,
                    skippedDisabledFrames = 10L,
                    warmupSkippedDisabledFrames = 11L,
                ),
            ),
        )

        val jsonText = DiagnosticsLogFormatter.formatJson(
            stats = stats,
            thermalStatus = ThermalStatus.NONE,
            deviceInfo = DiagnosticsDeviceInfo("OEM \"X\" \\ Model\nA", "15", 35),
        )
        val root = Json.parseToJsonElement(jsonText).jsonObject
        assertEquals("OEM \"X\" \\ Model\nA", root["device"]!!.jsonObject["model"]!!.jsonPrimitive.content)
        assertEquals("Vendor \"Quoted\" \\ Line\nTwo", root["gl"]!!.jsonObject["vendor"]!!.jsonPrimitive.content)
        assertEquals("Adreno \"750\"\tRev\\2", root["gl"]!!.jsonObject["renderer"]!!.jsonPrimitive.content)

        val gpu = root["gpu"]!!.jsonObject
        assertEquals(1, gpu["disjointEventsCount"]!!.jsonPrimitive.int)
        assertEquals(9, gpu["lifetimeDisjointEventsCount"]!!.jsonPrimitive.int)
        val warmup = gpu["warmup"]!!.jsonObject
        assertEquals(5, warmup["disjointEventsCount"]!!.jsonPrimitive.int)
        assertEquals(6, warmup["disjointInvalidatedQueries"]!!.jsonPrimitive.int)
        assertEquals(7, warmup["skippedRingFullQueries"]!!.jsonPrimitive.int)
        assertEquals(8, warmup["invalidResultCount"]!!.jsonPrimitive.int)
        assertEquals(11, warmup["bloomSkippedDisabledFrames"]!!.jsonPrimitive.int)
    }

    @Test
    fun hudTierSummaryUsesSampledSnapshotOnlyWhenGovernorReasonChangesAtSameTier() {
        val manualBattery = FrameStats(
            tier = TierProfile.BATTERY,
            governorReason = null,
            sceneWidth = 594,
            sceneHeight = 1320,
        )
        val thermalBattery = manualBattery.copy(governorReason = "Thermal")

        // HUD helper takes only the sampled FrameStats snapshot (no live governorReason input).
        assertEquals("Battery", formatSnapshotTierSummary(manualBattery))
        assertEquals("Battery (Thermal)", formatSnapshotTierSummary(thermalBattery))

        val manualJson = Json.parseToJsonElement(
            DiagnosticsLogFormatter.formatJson(manualBattery, ThermalStatus.NONE, DiagnosticsDeviceInfo("Pixel", "15", 35)),
        ).jsonObject["session"]!!.jsonObject
        val thermalJson = Json.parseToJsonElement(
            DiagnosticsLogFormatter.formatJson(thermalBattery, ThermalStatus.SEVERE, DiagnosticsDeviceInfo("Pixel", "15", 35)),
        ).jsonObject["session"]!!.jsonObject

        assertEquals("BATTERY", manualJson["activeTier"]!!.jsonPrimitive.content)
        assertEquals(JsonNull, manualJson["governorReason"])
        assertEquals("BATTERY", thermalJson["activeTier"]!!.jsonPrimitive.content)
        assertEquals("Thermal", thermalJson["governorReason"]!!.jsonPrimitive.content)
    }
}

