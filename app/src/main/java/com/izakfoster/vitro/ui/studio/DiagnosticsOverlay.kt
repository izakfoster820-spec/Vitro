package com.izakfoster.vitro.ui.studio

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.izakfoster.vitro.gl.FrameStats
import com.izakfoster.vitro.gl.TierProfile
import com.izakfoster.vitro.ui.theme.ObsidianMonoStyle
import com.izakfoster.vitro.ui.theme.ObsidianTokens
import com.izakfoster.vitro.ui.theme.obsidianGlass
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import java.util.Locale

/**
 * Studio-only Compose diagnostics HUD sampled from [RenderThread.stats] at ~2 Hz (§6.4).
 * Uses `GlassScrim` backing so monochrome metrics keep >= 4.5:1 contrast over bright shaders.
 */
@Composable
fun DiagnosticsOverlay(
    visible: Boolean,
    statsFlow: StateFlow<FrameStats>,
    effectiveTier: TierProfile,
    governorReason: String?,
    modifier: Modifier = Modifier,
) {
    if (!visible) return

    var sampled by remember(statsFlow) { mutableStateOf(statsFlow.value) }
    LaunchedEffect(statsFlow, visible) {
        sampled = statsFlow.value
        while (true) {
            delay(DIAGNOSTICS_SAMPLE_INTERVAL_MS)
            sampled = statsFlow.value
        }
    }

    val tierText = remember(effectiveTier, governorReason) {
        val base = when (effectiveTier) {
            TierProfile.BATTERY -> "Battery"
            TierProfile.BALANCED -> "Balanced"
            TierProfile.ULTRA -> "Ultra"
        }
        if (governorReason.isNullOrBlank()) base else "$base ($governorReason)"
    }
    val sceneText = if (sampled.sceneWidth > 0 && sampled.sceneHeight > 0) {
        "${sampled.sceneWidth}×${sampled.sceneHeight}"
    } else {
        "--"
    }
    val fpsText = String.format(Locale.US, "%.1f", sampled.fps)
    val frameMsText = String.format(Locale.US, "%.1f ms", sampled.frameMs)
    val rendererText = sampled.glRenderer.ifBlank { "--" }

    Column(
        modifier = modifier
            .testTag("diagnostics_overlay")
            .widthIn(min = 216.dp, max = 300.dp)
            .obsidianGlass(
                shape = RoundedCornerShape(12.dp),
                containerColor = ObsidianTokens.GlassScrim,
                borderColor = ObsidianTokens.HairlineControl,
                grainAlpha = 0.02f,
                specularHighlight = true,
            )
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        DiagRow(label = "Preview FPS", value = fpsText)
        DiagRow(label = "Frame (p50)", value = frameMsText)
        DiagRow(label = "Tier", value = tierText)
        DiagRow(label = "Scene", value = sceneText)
        DiagRow(label = "HDR", value = sampled.hdrFormat.label)
        DiagRow(label = "Renderer", value = rendererText)
    }
}

@Composable
private fun DiagRow(
    label: String,
    value: String,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = ObsidianTokens.TextSecondary,
            modifier = Modifier.padding(end = 12.dp),
        )
        Text(
            text = value,
            style = ObsidianMonoStyle,
            color = ObsidianTokens.TextPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

private const val DIAGNOSTICS_SAMPLE_INTERVAL_MS: Long = 500L
