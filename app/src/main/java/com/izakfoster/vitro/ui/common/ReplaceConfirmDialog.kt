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
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.izakfoster.vitro.pkg.model.InstalledPackage
import com.izakfoster.vitro.pkg.model.Manifest
import com.izakfoster.vitro.ui.theme.ObsidianTokens

/**
 * Confirmation dialog shown when an incoming `.vtr` package matches an already installed id (§2.5).
 */
@Composable
fun ReplaceConfirmDialog(
    existing: InstalledPackage,
    incoming: Manifest,
    isActiveWallpaper: Boolean,
    onConfirm: () -> Unit,
    onCancel: () -> Unit,
) {
    Dialog(
        onDismissRequest = onCancel,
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
                    text = "Replace package?",
                    style = MaterialTheme.typography.headlineSmall,
                    color = ObsidianTokens.TextPrimary,
                )

                Text(
                    text = "A package with id ${existing.id} is already installed.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = ObsidianTokens.TextSecondary,
                )

                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    HorizontalDivider(color = ObsidianTokens.HairlineBorder)
                    VersionRow(
                        label = "Installed",
                        name = existing.manifest.name,
                        version = existing.manifest.version,
                    )
                    HorizontalDivider(color = ObsidianTokens.HairlineBorder)
                    VersionRow(
                        label = "Incoming",
                        name = incoming.name,
                        version = incoming.version,
                    )
                    HorizontalDivider(color = ObsidianTokens.HairlineBorder)
                }

                if (isActiveWallpaper) {
                    Text(
                        text = "This package is your active wallpaper and will reload automatically after replacing.",
                        style = MaterialTheme.typography.bodySmall,
                        color = ObsidianTokens.TextSecondary,
                    )
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                ) {
                    TextButton(
                        onClick = onCancel,
                        modifier = Modifier.heightIn(min = 48.dp),
                        colors = ButtonDefaults.textButtonColors(
                            contentColor = ObsidianTokens.TextSecondary,
                        ),
                    ) {
                        Text(text = "Cancel", style = MaterialTheme.typography.labelLarge)
                    }
                    Button(
                        onClick = onConfirm,
                        modifier = Modifier.heightIn(min = 48.dp),
                        shape = RoundedCornerShape(10.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = ObsidianTokens.TextPrimary,
                            contentColor = ObsidianTokens.Canvas,
                        ),
                    ) {
                        Text(text = "Replace", style = MaterialTheme.typography.labelLarge)
                    }
                }
            }
        }
    }
}

@Composable
private fun VersionRow(
    label: String,
    name: String,
    version: String,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodySmall,
                color = ObsidianTokens.TextSecondary,
            )
            Text(
                text = name,
                style = MaterialTheme.typography.titleSmall,
                color = ObsidianTokens.TextPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Text(
            text = "v$version",
            style = MaterialTheme.typography.bodyMedium,
            color = ObsidianTokens.TextPrimary,
        )
    }
}
