package com.izakfoster.vitro.ui.studio

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.izakfoster.vitro.gl.CpuFrameStatsSnapshot
import com.izakfoster.vitro.gl.FramePacingSnapshot
import com.izakfoster.vitro.gl.FrameStats
import com.izakfoster.vitro.gl.GpuPassState
import com.izakfoster.vitro.gl.GpuPassStats
import com.izakfoster.vitro.gl.GpuPassTimer
import com.izakfoster.vitro.gl.MeasurementPhase
import com.izakfoster.vitro.gl.TierProfile
import com.izakfoster.vitro.signals.ThermalStatus
import com.izakfoster.vitro.ui.theme.ObsidianMonoStyle
import com.izakfoster.vitro.ui.theme.ObsidianTokens
import com.izakfoster.vitro.ui.theme.obsidianGlass
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import java.util.Locale

/**
 * Studio-only Compose diagnostics HUD sampled from [RenderThread.stats] at ~2 Hz (§6.4).
 *
 * Clearly separates CPU work, optional GPU pass timing (`GL_EXT_disjoint_timer_query`),
 * Frame Pacing (explicitly labeled as proxy vs actual), and OS Thermal status.
 */
@Composable
fun DiagnosticsOverlay(
    visible: Boolean,
    statsFlow: StateFlow<FrameStats>,
    effectiveTier: TierProfile,
    governorReason: String?,
    thermalStatus: ThermalStatus = ThermalStatus.UNAVAILABLE,
    modifier: Modifier = Modifier,
) {
    if (!visible) return

    val context = LocalContext.current
    var sampled by remember(statsFlow) { mutableStateOf(statsFlow.value) }
    var copiedFeedback by remember { mutableStateOf(false) }

    LaunchedEffect(statsFlow, visible) {
        sampled = statsFlow.value
        while (true) {
            delay(DIAGNOSTICS_SAMPLE_INTERVAL_MS)
            sampled = statsFlow.value
        }
    }

    LaunchedEffect(copiedFeedback) {
        if (copiedFeedback) {
            delay(COPY_FEEDBACK_DURATION_MS)
            copiedFeedback = false
        }
    }

    val snapshotGovernorReason = sampled.governorReason
        ?: governorReason.takeIf { sampled.tier == effectiveTier }
    val tierText = formatTierSummary(sampled.tier, snapshotGovernorReason)
    val sceneText = if (sampled.sceneWidth > 0 && sampled.sceneHeight > 0) {
        "${sampled.sceneWidth}×${sampled.sceneHeight}"
    } else {
        "N/A"
    }
    val fpsText = String.format(Locale.US, "%.1f", sampled.fps)
    val rendererText = sampled.glRenderer.ifBlank { "N/A" }

    val cpu = sampled.cpuStats
    val gpu = sampled.gpuStats
    val pacing = sampled.pacingStats

    val cpuStateText = when (cpu.phase) {
        MeasurementPhase.WARMING_UP -> "Warming up (${cpu.warmupCompleted}/${cpu.warmupTarget})"
        MeasurementPhase.SUSTAINED_MEASUREMENT -> "Sustained"
        MeasurementPhase.INSUFFICIENT_DATA -> if (cpu.warmupCompleted >= cpu.warmupTarget) {
            "Insufficient (${cpu.sustainedSampleCount}/${cpu.minSustainedSamples})"
        } else {
            "Insufficient data"
        }
    }
    val cpuSamplesText = buildString {
        append("${cpu.sustainedSampleCount}/${cpu.windowCapacity}")
        if (cpu.invalidFrameCount > 0L) {
            append(" · inv ${cpu.invalidFrameCount}")
        }
    }
    val cpuPercentilesText = if (cpu.p50Ms != null && cpu.p95Ms != null && cpu.p99Ms != null) {
        String.format(Locale.US, "%.2f / %.2f / %.2f ms", cpu.p50Ms, cpu.p95Ms, cpu.p99Ms)
    } else {
        "N/A"
    }
    val emaText = formatCpuFrameAndSwapEma(cpu)

    val gpuExtText = when {
        gpu.supported -> "Available (${gpu.counterBits}b)"
        gpu.extensionAdvertised -> "Rejected"
        else -> "Unavailable"
    }
    val gpuCountersText = "disj ${gpu.disjointEventsCount}(${gpu.totalDisjointInvalidatedCount}) · " +
        "skip ${gpu.totalSkippedRingFullCount} · inv ${gpu.totalInvalidResultCount}"

    val displayText = formatDisplayRefreshRate(pacing)
    val targetText = String.format(
        Locale.US,
        "%.1f fps (%.1f ms)",
        pacing.targetFps,
        pacing.targetIntervalMs,
    )
    val intervalText = formatPairMs(pacing.proxyIntervalP50Ms, pacing.proxyIntervalP95Ms)
    val swapText = formatPairMs(pacing.swapDurationP50Ms, pacing.swapDurationP95Ms)
    val delayedText = pacing.delayedFrameEstimatePercent?.let { pct ->
        String.format(Locale.US, "%d (%.1f%%)", pacing.delayedFrameEstimateCount, pct)
    } ?: "N/A"

    Column(
        modifier = modifier
            .testTag("diagnostics_overlay")
            .widthIn(min = 252.dp, max = 332.dp)
            .heightIn(max = 390.dp)
            .obsidianGlass(
                shape = RoundedCornerShape(12.dp),
                containerColor = ObsidianTokens.GlassScrim,
                borderColor = ObsidianTokens.HairlineControl,
                grainAlpha = 0.02f,
                specularHighlight = true,
            )
            .pointerInput(Unit) { detectTapGestures { } }
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 11.dp, vertical = 9.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        // Header row with Preview FPS + Copy Log button (uses latest immutable FrameStats snapshot).
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Preview FPS",
                    style = CompactLabelStyle,
                    color = ObsidianTokens.TextSecondary,
                )
                Text(
                    text = fpsText,
                    style = CompactMonoStyle.copy(fontWeight = FontWeight.Medium),
                    color = ObsidianTokens.TextPrimary,
                )
            }
            CopyLogPillButton(
                copied = copiedFeedback,
                onClick = {
                    val latestStats = statsFlow.value
                    val snapshotText = DiagnosticsLogFormatter.formatJson(
                        stats = latestStats,
                        thermalStatus = thermalStatus,
                        deviceInfo = DiagnosticsDeviceInfo.fromAndroidBuild(),
                    )
                    val clipboard = context.getSystemService(ClipboardManager::class.java)
                    if (clipboard != null) {
                        clipboard.setPrimaryClip(ClipData.newPlainText("Vitro Diagnostics", snapshotText))
                        copiedFeedback = true
                    }
                },
            )
        }

        DiagRow(label = "Tier / Scene", value = "$tierText · $sceneText")
        DiagRow(label = "HDR / GL", value = "${sampled.hdrFormat.label} · $rendererText")

        SectionDivider()
        SectionHeader("CPU")
        DiagRow(label = "State", value = cpuStateText)
        DiagRow(label = "Work p50/95/99", value = cpuPercentilesText)
        DiagRow(label = "Samples", value = cpuSamplesText)
        DiagRow(label = "Frame+Swap EMA", value = emaText)

        SectionDivider()
        SectionHeader("GPU")
        DiagRow(label = "Timer ext", value = gpuExtText)
        if (gpu.supported) {
            DiagRow(label = "Scene p50/p95", value = formatGpuPass(gpu.scene, gpu.minSustainedSamples))
            DiagRow(label = "Bloom p50/p95", value = formatGpuPass(gpu.bloom, gpu.minSustainedSamples))
            DiagRow(label = "Comp p50/p95", value = formatGpuPass(gpu.composite, gpu.minSustainedSamples))
            DiagRow(label = "Queries", value = gpuCountersText)
        } else {
            DiagRow(label = "Passes", value = "N/A")
            DiagRow(
                label = "Reason",
                value = gpu.unavailableReason ?: "Unavailable",
                maxLines = 2,
            )
        }

        SectionDivider()
        SectionHeader("Frame Pacing")
        DiagRow(label = "Source", value = pacing.source.label)
        DiagRow(label = "Display", value = displayText)
        DiagRow(label = "Target", value = targetText)
        DiagRow(label = "Interval p50/95", value = intervalText)
        DiagRow(label = "Swap p50/p95", value = swapText)
        DiagRow(label = "Delayed est.", value = delayedText)

        SectionDivider()
        SectionHeader("Thermal")
        DiagRow(label = "OS status", value = thermalStatus.label)
    }
}

@Composable
private fun CopyLogPillButton(
    copied: Boolean,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(7.dp)
    Box(
        modifier = Modifier
            .clip(shape)
            .background(
                if (copied) ObsidianTokens.SurfaceSelected else ObsidianTokens.SurfaceElevated,
                shape,
            )
            .border(1.dp, ObsidianTokens.HairlineControl, shape)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 3.dp)
            .testTag("diagnostics_copy_log"),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = if (copied) "Copied" else "Copy Log",
            style = CompactMonoStyle.copy(fontSize = 10.sp),
            color = if (copied) ObsidianTokens.SuccessText else ObsidianTokens.TextPrimary,
            maxLines = 1,
            softWrap = false,
        )
    }
}

@Composable
private fun SectionDivider() {
    HorizontalDivider(
        thickness = 0.5.dp,
        color = ObsidianTokens.HairlineSubtle,
        modifier = Modifier.padding(vertical = 2.dp),
    )
}

@Composable
private fun SectionHeader(title: String) {
    Text(
        text = title.uppercase(Locale.US),
        style = MaterialTheme.typography.labelSmall.copy(
            fontSize = 10.sp,
            letterSpacing = 0.8.sp,
            fontWeight = FontWeight.SemiBold,
        ),
        color = ObsidianTokens.TextMuted,
    )
}

@Composable
private fun DiagRow(
    label: String,
    value: String,
    maxLines: Int = 1,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.Top,
    ) {
        Text(
            text = label,
            style = CompactLabelStyle,
            color = ObsidianTokens.TextSecondary,
            modifier = Modifier.padding(end = 8.dp),
            maxLines = 1,
            softWrap = false,
        )
        Text(
            text = value,
            style = CompactMonoStyle,
            color = ObsidianTokens.TextPrimary,
            maxLines = maxLines,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

internal fun formatTierSummary(tier: TierProfile, governorReason: String?): String {
    val base = when (tier) {
        TierProfile.BATTERY -> "Battery"
        TierProfile.BALANCED -> "Balanced"
        TierProfile.ULTRA -> "Ultra"
    }
    return if (governorReason.isNullOrBlank()) base else "$base ($governorReason)"
}

internal fun formatCpuFrameAndSwapEma(cpu: CpuFrameStatsSnapshot): String {
    return cpu.emaFrameAndSwapMs?.let { String.format(Locale.US, "%.2f ms", it) } ?: "N/A"
}

internal fun formatDisplayRefreshRate(pacing: FramePacingSnapshot): String {
    val base = String.format(Locale.US, "%.1f Hz", pacing.displayRefreshRateHz)
    return if (pacing.displayRefreshRateFallback) "$base (fallback)" else base
}

private fun formatPairMs(p50: Double?, p95: Double?): String {
    return if (p50 != null && p95 != null) {
        String.format(Locale.US, "%.2f / %.2f ms", p50, p95)
    } else {
        "N/A"
    }
}

internal fun formatGpuPass(
    stats: GpuPassStats,
    minSustainedSamples: Int = GpuPassTimer.DEFAULT_MIN_SUSTAINED_SAMPLES,
): String = when (stats.state) {
    GpuPassState.UNAVAILABLE -> "N/A"
    GpuPassState.NO_SAMPLES -> "N/A (0/$minSustainedSamples)"
    GpuPassState.INSUFFICIENT_SAMPLES -> "N/A (${stats.sampleCount}/$minSustainedSamples)"
    GpuPassState.SKIPPED -> "Skipped (disabled)"
    GpuPassState.MEASURED -> formatPairMs(stats.p50Ms, stats.p95Ms)
}

private val CompactLabelStyle = ObsidianMonoStyle.copy(
    fontSize = 11.sp,
    lineHeight = 14.sp,
)

private val CompactMonoStyle = ObsidianMonoStyle.copy(
    fontSize = 11.sp,
    lineHeight = 14.sp,
)

private const val DIAGNOSTICS_SAMPLE_INTERVAL_MS: Long = 500L
private const val COPY_FEEDBACK_DURATION_MS: Long = 1_500L
