package com.izakfoster.vitro.ui.studio

import android.os.Build
import com.izakfoster.vitro.gl.FrameStats
import com.izakfoster.vitro.gl.GlCaps
import com.izakfoster.vitro.gl.GpuPassStats
import com.izakfoster.vitro.gl.TierProfile
import com.izakfoster.vitro.signals.ThermalStatus
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import kotlin.math.roundToLong

data class DiagnosticsDeviceInfo(
    val deviceModel: String?,
    val androidVersion: String?,
    val apiLevel: Int?,
) {
    companion object {
        fun fromAndroidBuild(): DiagnosticsDeviceInfo {
            val manufacturer = Build.MANUFACTURER?.trim().orEmpty()
            val model = Build.MODEL?.trim().orEmpty()
            val combinedModel = when {
                manufacturer.isEmpty() && model.isEmpty() -> null
                manufacturer.isEmpty() -> model
                model.isEmpty() -> manufacturer
                model.startsWith(manufacturer, ignoreCase = true) -> model
                else -> "$manufacturer $model"
            }
            val release = Build.VERSION.RELEASE?.trim()?.takeIf { it.isNotEmpty() }
            val sdk = Build.VERSION.SDK_INT.takeIf { it > 0 }
            return DiagnosticsDeviceInfo(
                deviceModel = combinedModel,
                androidVersion = release,
                apiLevel = sdk,
            )
        }
    }
}

/**
 * Formats a structured, copy-ready JSON diagnostics snapshot for clipboard export.
 *
 * Pure formatting logic with no file I/O or render-thread interaction. Missing values are
 * explicitly emitted as `null` or `"N/A"` and never fabricated.
 */
object DiagnosticsLogFormatter {

    private val prettyJson = Json {
        prettyPrint = true
        encodeDefaults = true
    }

    fun formatJson(
        stats: FrameStats,
        effectiveTier: TierProfile,
        governorReason: String?,
        thermalStatus: ThermalStatus,
        deviceInfo: DiagnosticsDeviceInfo,
    ): String {
        val obj = buildSnapshotObject(
            stats = stats,
            effectiveTier = effectiveTier,
            governorReason = governorReason,
            thermalStatus = thermalStatus,
            deviceInfo = deviceInfo,
        )
        return prettyJson.encodeToString(JsonObject.serializer(), obj)
    }

    internal fun buildSnapshotObject(
        stats: FrameStats,
        effectiveTier: TierProfile,
        governorReason: String?,
        thermalStatus: ThermalStatus,
        deviceInfo: DiagnosticsDeviceInfo,
    ): JsonObject {
        val cpu = stats.cpuStats
        val gpu = stats.gpuStats
        val pacing = stats.pacingStats

        val sceneResolution = if (stats.sceneWidth > 0 && stats.sceneHeight > 0) {
            "${stats.sceneWidth}x${stats.sceneHeight}"
        } else {
            "N/A"
        }

        return buildJsonObject {
            put("schema", "vitro-stage1-diagnostics-v1")
            put("packageId", stats.activePackageId ?: "N/A")
            putJsonObject("device") {
                put("model", deviceInfo.deviceModel ?: "N/A")
                put(
                    "androidVersion",
                    when {
                        deviceInfo.androidVersion != null && deviceInfo.apiLevel != null ->
                            "Android ${deviceInfo.androidVersion} (API ${deviceInfo.apiLevel})"
                        deviceInfo.androidVersion != null -> "Android ${deviceInfo.androidVersion}"
                        deviceInfo.apiLevel != null -> "API ${deviceInfo.apiLevel}"
                        else -> "N/A"
                    },
                )
            }
            putJsonObject("gl") {
                put("vendor", stats.glVendor.ifBlank { "N/A" })
                put("renderer", stats.glRenderer.ifBlank { "N/A" })
                put("version", stats.glVersion.ifBlank { "N/A" })
                put("hdrFormat", stats.hdrFormat.label)
                put("glErrorCount", stats.glErrorCount)
                put("contextGeneration", stats.contextGeneration)
            }
            putJsonObject("session") {
                put("renderState", stats.state.name)
                put("activeTier", effectiveTier.name)
                put("governorReason", governorReason?.takeIf { it.isNotBlank() }?.let(::JsonPrimitive) ?: JsonNull)
                put("sceneResolution", sceneResolution)
                put("sceneWidth", if (stats.sceneWidth > 0) JsonPrimitive(stats.sceneWidth) else JsonNull)
                put("sceneHeight", if (stats.sceneHeight > 0) JsonPrimitive(stats.sceneHeight) else JsonNull)
                put("previewFps", roundedOrNull(stats.fps.toDouble().takeIf { it > 0.0 }, decimals = 2))
                put("warmupState", cpu.phase.name)
                put("warmupCompletedFrames", cpu.warmupCompleted)
                put("warmupTargetFrames", cpu.warmupTarget)
                put("rollingWindowSize", cpu.windowCapacity)
                put("elapsedSustainedMs", roundedOrNull(cpu.elapsedSustainedMs, decimals = 2))
            }
            putJsonObject("thermal") {
                put("status", thermalStatus.label)
                put("source", "PowerManager.currentThermalStatus")
                put("note", "OS thermal status only; does not prove GPU frequency throttling.")
            }
            putJsonObject("cpu") {
                put("phase", cpu.phase.name)
                put("workP50Ms", roundedOrNull(cpu.p50Ms, decimals = 3))
                put("workP95Ms", roundedOrNull(cpu.p95Ms, decimals = 3))
                put("workP99Ms", roundedOrNull(cpu.p99Ms, decimals = 3))
                put("sustainedSampleCount", cpu.sustainedSampleCount)
                put("rollingWindowSize", cpu.windowCapacity)
                put("frameAndSwapEmaMs", roundedOrNull(cpu.emaFrameAndSwapMs, decimals = 3))
                put("invalidFrameCount", cpu.invalidFrameCount)
            }
            putJsonObject("gpu") {
                put("extension", GlCaps.EXT_DISJOINT_TIMER_QUERY)
                put("extensionAdvertised", gpu.extensionAdvertised)
                put("supported", gpu.supported)
                put("counterBits", if (gpu.counterBits > 0) JsonPrimitive(gpu.counterBits) else JsonNull)
                put("unavailableReason", gpu.unavailableReason?.let(::JsonPrimitive) ?: JsonNull)
                put("scene", buildGpuPassObject(gpu.scene))
                put("bloom", buildGpuPassObject(gpu.bloom))
                put("composite", buildGpuPassObject(gpu.composite))
                put("disjointEventsCount", gpu.disjointEventsCount)
                put("disjointInvalidatedQueries", gpu.totalDisjointInvalidatedCount)
                put("skippedRingFullQueries", gpu.totalSkippedRingFullCount)
                put("invalidResultCount", gpu.totalInvalidResultCount)
            }
            putJsonObject("framePacing") {
                put("measurementSource", pacing.source.name)
                put("measurementSourceLabel", pacing.source.label)
                put("isActualPresentationMeasurement", pacing.actualPresentationSupported)
                put("limitationNote", pacing.sourceLimitationNote)
                put("actualPresentationIntervalP50Ms", roundedOrNull(pacing.actualIntervalP50Ms, decimals = 3))
                put("actualPresentationIntervalP95Ms", roundedOrNull(pacing.actualIntervalP95Ms, decimals = 3))
                put("proxyRenderLoopIntervalP50Ms", roundedOrNull(pacing.proxyIntervalP50Ms, decimals = 3))
                put("proxyRenderLoopIntervalP95Ms", roundedOrNull(pacing.proxyIntervalP95Ms, decimals = 3))
                put("swapDurationP50Ms", roundedOrNull(pacing.swapDurationP50Ms, decimals = 3))
                put("swapDurationP95Ms", roundedOrNull(pacing.swapDurationP95Ms, decimals = 3))
                put("targetFps", roundedOrNull(pacing.targetFps, decimals = 2))
                put("targetIntervalMs", roundedOrNull(pacing.targetIntervalMs, decimals = 3))
                put("intervalSampleCount", pacing.intervalSampleCount)
                put("delayedFrameEstimateCount", pacing.delayedFrameEstimateCount)
                put("delayedFrameEstimatePercent", roundedOrNull(pacing.delayedFrameEstimatePercent, decimals = 2))
                put("delayedFrameThresholdMultiplier", pacing.delayedFrameThresholdMultiplier)
                put("invalidTimestampCount", pacing.invalidTimestampCount)
            }
            putJsonObject("counters") {
                put("cpuInvalidFrames", cpu.invalidFrameCount)
                put("pacingInvalidTimestamps", pacing.invalidTimestampCount)
                put("gpuDisjointEvents", gpu.disjointEventsCount)
                put("gpuDisjointInvalidatedQueries", gpu.totalDisjointInvalidatedCount)
                put("gpuSkippedRingFullQueries", gpu.totalSkippedRingFullCount)
                put("gpuInvalidResults", gpu.totalInvalidResultCount)
                put("bloomSkippedDisabledFrames", gpu.bloom.skippedDisabledFrames)
            }
        }
    }

    private fun buildGpuPassObject(pass: GpuPassStats): JsonObject = buildJsonObject {
        put("state", pass.state.name)
        put("p50Ms", roundedOrNull(pass.p50Ms, decimals = 3))
        put("p95Ms", roundedOrNull(pass.p95Ms, decimals = 3))
        put("sampleCount", pass.sampleCount)
        put("skippedDisabledFrames", pass.skippedDisabledFrames)
        put("skippedRingFullCount", pass.skippedRingFullCount)
        put("disjointInvalidatedCount", pass.disjointInvalidatedCount)
        put("invalidResultCount", pass.invalidResultCount)
    }

    private fun roundedOrNull(value: Double?, decimals: Int): kotlinx.serialization.json.JsonElement {
        if (value == null || !value.isFinite()) return JsonNull
        var factor = 1.0
        repeat(decimals) { factor *= 10.0 }
        val rounded = (value * factor).roundToLong().toDouble() / factor
        return JsonPrimitive(rounded)
    }
}
