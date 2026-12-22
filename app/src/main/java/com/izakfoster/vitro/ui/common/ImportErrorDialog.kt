package com.izakfoster.vitro.ui.common

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.izakfoster.vitro.pkg.model.ImportError
import com.izakfoster.vitro.ui.theme.ObsidianMonoStyle
import com.izakfoster.vitro.ui.theme.ObsidianTokens
import com.izakfoster.vitro.ui.theme.VitroIcons

/**
 * Structured `.vtr` import error dialog (§6.3) displaying stage + code, plain message,
 * monospace source excerpt with highlighted error line, and a one-tap Markdown report copy.
 */
@Composable
fun ImportErrorDialog(
    error: ImportError,
    glRenderer: String?,
    appVersion: String,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    var copied by remember(error) { mutableStateOf(false) }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp),
            shape = RoundedCornerShape(20.dp),
            color = ObsidianTokens.Surface,
            tonalElevation = 0.dp,
            border = androidx.compose.foundation.BorderStroke(1.dp, ObsidianTokens.HairlineBorderStrong),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(20.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Icon(
                        imageVector = VitroIcons.Error,
                        contentDescription = null,
                        tint = ObsidianTokens.ErrorText,
                        modifier = Modifier.size(20.dp),
                    )
                    Text(
                        text = "${stageDisplayName(error.stage)} (${error.code})",
                        style = MaterialTheme.typography.headlineSmall,
                        color = ObsidianTokens.TextPrimary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                Text(
                    text = error.message,
                    style = MaterialTheme.typography.bodyMedium,
                    color = ObsidianTokens.TextPrimary,
                )

                val locationMeta = buildLocationMeta(error)
                if (locationMeta != null) {
                    Text(
                        text = locationMeta,
                        style = ObsidianMonoStyle,
                        color = ObsidianTokens.TextSecondary,
                    )
                }

                val excerpt = error.excerpt
                if (!excerpt.isNullOrEmpty()) {
                    val codeShape = RoundedCornerShape(10.dp)
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(codeShape)
                            .background(ObsidianTokens.Canvas, codeShape)
                            .border(1.dp, ObsidianTokens.HairlineBorder, codeShape)
                            .horizontalScroll(rememberScrollState())
                            .padding(vertical = 8.dp),
                    ) {
                        Column {
                            for ((lineNo, text) in excerpt) {
                                val isErrorLine = lineNo == error.line
                                val rowBg = if (isErrorLine) ObsidianTokens.ErrorContainer else Color.Transparent
                                val lineNumColor = if (isErrorLine) ObsidianTokens.ErrorText else ObsidianTokens.TextSecondary
                                val codeColor = if (isErrorLine) ObsidianTokens.ErrorText else ObsidianTokens.TextPrimary
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .background(rowBg)
                                        .padding(horizontal = 12.dp, vertical = 2.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = lineNo.toString().padStart(3, ' '),
                                        style = ObsidianMonoStyle,
                                        color = lineNumColor,
                                    )
                                    Spacer(modifier = Modifier.width(12.dp))
                                    Text(
                                        text = text.ifEmpty { " " },
                                        style = ObsidianMonoStyle,
                                        color = codeColor,
                                        softWrap = false,
                                    )
                                }
                            }
                        }
                    }
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(
                        onClick = onDismiss,
                        modifier = Modifier.heightIn(min = 48.dp),
                        colors = ButtonDefaults.textButtonColors(
                            contentColor = ObsidianTokens.TextSecondary,
                        ),
                    ) {
                        Text(text = "Dismiss", style = MaterialTheme.typography.labelLarge)
                    }

                    Button(
                        onClick = {
                            val report = buildImportErrorReport(
                                error = error,
                                glRenderer = glRenderer,
                                appVersion = appVersion,
                            )
                            val clipboard = context.getSystemService(ClipboardManager::class.java)
                            clipboard?.setPrimaryClip(
                                ClipData.newPlainText("Vitro import error report", report),
                            )
                            copied = true
                        },
                        modifier = Modifier.heightIn(min = 48.dp),
                        shape = RoundedCornerShape(10.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = ObsidianTokens.TextPrimary,
                            contentColor = ObsidianTokens.Canvas,
                        ),
                    ) {
                        Icon(
                            imageVector = if (copied) VitroIcons.Check else VitroIcons.Copy,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = if (copied) "Copied" else "Copy report",
                            style = MaterialTheme.typography.labelLarge,
                        )
                    }
                }
            }
        }
    }
}

private fun buildLocationMeta(error: ImportError): String? {
    val parts = buildList {
        if (!error.file.isNullOrBlank()) {
            val loc = buildString {
                append(error.file)
                if (error.line != null) {
                    append(":${error.line}")
                    if (error.column != null) {
                        append(":${error.column}")
                    }
                }
            }
            add(loc)
        }
        if (!error.jsonPath.isNullOrBlank()) {
            add(error.jsonPath)
        }
    }
    return parts.takeIf { it.isNotEmpty() }?.joinToString("  ")
}
