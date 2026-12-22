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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.izakfoster.vitro.pkg.model.InstalledPackage
import com.izakfoster.vitro.ui.theme.ObsidianTokens

@Composable
fun DeleteConfirmDialog(
    pkg: InstalledPackage,
    isActiveWallpaper: Boolean,
    onConfirm: () -> Unit,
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
                    text = "Delete ${pkg.manifest.name}?",
                    style = MaterialTheme.typography.headlineSmall,
                    color = ObsidianTokens.TextPrimary,
                )

                Text(
                    text = if (isActiveWallpaper) {
                        "This is your active wallpaper. Deleting it clears the active configuration and switches the live wallpaper to safe mode."
                    } else {
                        "This removes the package files from this device. Saved presets referencing it will be marked as orphaned."
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (isActiveWallpaper) ObsidianTokens.ErrorText else ObsidianTokens.TextSecondary,
                )

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                ) {
                    TextButton(
                        onClick = onDismiss,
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
                            containerColor = ObsidianTokens.Error,
                            contentColor = ObsidianTokens.OnError,
                        ),
                    ) {
                        Text(text = "Delete", style = MaterialTheme.typography.labelLarge)
                    }
                }
            }
        }
    }
}
