package com.izakfoster.vitro.ui.studio

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.izakfoster.vitro.ui.theme.ObsidianTokens
import com.izakfoster.vitro.ui.theme.VitroIcons

/**
 * Minimal Strike 5 placeholder stub for the Studio destination.
 * Live GL PreviewSurface, dynamic controls, presets, and diagnostics arrive in Strike 6.
 */
@Composable
fun StudioPlaceholderScreen(
    packageName: String,
    presetName: String?,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier.fillMaxSize(),
        color = ObsidianTokens.Canvas,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .safeDrawingPadding(),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(
                    onClick = onBack,
                    modifier = Modifier.size(48.dp),
                ) {
                    Icon(
                        imageVector = VitroIcons.ArrowBack,
                        contentDescription = "Back",
                        tint = ObsidianTokens.TextPrimary,
                    )
                }
                Column(modifier = Modifier.weight(1f).padding(start = 4.dp, end = 16.dp)) {
                    Text(
                        text = packageName,
                        style = MaterialTheme.typography.titleMedium,
                        color = ObsidianTokens.TextPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (!presetName.isNullOrBlank()) {
                        Text(
                            text = presetName,
                            style = MaterialTheme.typography.bodySmall,
                            color = ObsidianTokens.TextSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 24.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    text = packageName,
                    style = MaterialTheme.typography.headlineSmall,
                    color = ObsidianTokens.TextPrimary,
                )
                Text(
                    text = "Live shader preview and parameter controls are coming in Studio.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = ObsidianTokens.TextSecondary,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }
        }
    }
}
