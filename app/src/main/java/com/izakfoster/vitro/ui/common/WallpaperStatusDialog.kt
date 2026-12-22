package com.izakfoster.vitro.ui.common

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.izakfoster.vitro.data.WallpaperStatus
import com.izakfoster.vitro.ui.theme.ObsidianMonoStyle
import com.izakfoster.vitro.ui.theme.ObsidianTokens

@Composable
fun WallpaperStatusDialog(
    status: WallpaperStatus,
    packageName: String?,
    onDismiss: () -> Unit,
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp),
            shape = RoundedCornerShape(20.dp),
            color = ObsidianTokens.Surface,
            tonalElevation = 0.dp,
            border = BorderStroke(1.dp, ObsidianTokens.HairlineBorderStrong),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = "Wallpaper status",
                    style = MaterialTheme.typography.headlineSmall,
                    color = ObsidianTokens.TextPrimary,
                )

                if (!status.message.isNullOrBlank()) {
                    Text(
                        text = status.message,
                        style = MaterialTheme.typography.bodyMedium,
                        color = ObsidianTokens.TextPrimary,
                    )
                }

                Column(modifier = Modifier.fillMaxWidth()) {
                    StatusDetailRow("State", status.state.name)
                    status.reason?.takeIf { it.isNotBlank() }?.let {
                        StatusDetailRow("Reason", it)
                    }
                    val pkgLabel = packageName ?: status.packageId
                    if (!pkgLabel.isNullOrBlank()) {
                        StatusDetailRow("Package", pkgLabel)
                    }
                    status.hdrFormat?.takeIf { it.isNotBlank() }?.let {
                        StatusDetailRow("HDR format", it)
                    }
                    status.glRenderer?.takeIf { it.isNotBlank() }?.let {
                        StatusDetailRow("GL renderer", it)
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    Button(
                        onClick = onDismiss,
                        modifier = Modifier.heightIn(min = 48.dp),
                        shape = RoundedCornerShape(10.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = ObsidianTokens.TextPrimary,
                            contentColor = ObsidianTokens.Canvas,
                        ),
                    ) {
                        Text(text = "Close", style = MaterialTheme.typography.labelLarge)
                    }
                }
            }
        }
    }
}

@Composable
private fun StatusDetailRow(label: String, value: String) {
    HorizontalDivider(color = ObsidianTokens.HairlineBorder)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = ObsidianTokens.TextSecondary,
            modifier = Modifier.padding(end = 12.dp),
        )
        Text(
            text = value,
            style = ObsidianMonoStyle,
            color = ObsidianTokens.TextPrimary,
        )
    }
}
