package com.izakfoster.vitro.ui.common

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.izakfoster.vitro.pkg.model.ImportError
import com.izakfoster.vitro.pkg.model.ImportWarning
import com.izakfoster.vitro.ui.theme.ObsidianMonoStyle
import com.izakfoster.vitro.ui.theme.ObsidianTokens
import com.izakfoster.vitro.ui.theme.VitroIcons

sealed interface ImportSummaryEntry {
    val label: String

    data class Succeeded(
        override val label: String,
        val replaced: Boolean,
        val warnings: List<ImportWarning> = emptyList(),
    ) : ImportSummaryEntry

    data class Failed(
        override val label: String,
        val error: ImportError,
    ) : ImportSummaryEntry

    data class Cancelled(
        override val label: String,
    ) : ImportSummaryEntry
}

/**
 * Multi-file import summary sheet (§2.5, §6.3) displaying check / warning / error status per file
 * and allowing users to tap failed items to open [ImportErrorDialog].
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ImportSummarySheet(
    entries: List<ImportSummaryEntry>,
    onSelectError: (ImportError) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = ObsidianTokens.Surface,
        contentColor = ObsidianTokens.TextPrimary,
        shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = "Import summary",
                style = MaterialTheme.typography.headlineSmall,
                color = ObsidianTokens.TextPrimary,
            )

            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 360.dp),
            ) {
                items(entries) { entry ->
                    SummaryRow(
                        entry = entry,
                        onSelectError = onSelectError,
                    )
                    HorizontalDivider(color = ObsidianTokens.HairlineBorder)
                }
            }

            Button(
                onClick = onDismiss,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp),
                shape = RoundedCornerShape(10.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = ObsidianTokens.TextPrimary,
                    contentColor = ObsidianTokens.Canvas,
                ),
            ) {
                Text(text = "Done", style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}

@Composable
private fun SummaryRow(
    entry: ImportSummaryEntry,
    onSelectError: (ImportError) -> Unit,
) {
    val clickModifier = if (entry is ImportSummaryEntry.Failed) {
        Modifier.clickable { onSelectError(entry.error) }
    } else {
        Modifier
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(clickModifier)
            .heightIn(min = 56.dp)
            .padding(vertical = 10.dp),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        val (icon, tint) = when (entry) {
            is ImportSummaryEntry.Succeeded -> if (entry.warnings.isEmpty()) {
                VitroIcons.Check to ObsidianTokens.SuccessText
            } else {
                VitroIcons.Warning to ObsidianTokens.WarningText
            }
            is ImportSummaryEntry.Failed -> VitroIcons.Error to ObsidianTokens.ErrorText
            is ImportSummaryEntry.Cancelled -> VitroIcons.Close to ObsidianTokens.TextSecondary
        }

        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = tint,
            modifier = Modifier
                .padding(top = 2.dp)
                .size(20.dp),
        )

        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = entry.label,
                style = MaterialTheme.typography.titleSmall,
                color = ObsidianTokens.TextPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )

            when (entry) {
                is ImportSummaryEntry.Succeeded -> {
                    val verb = if (entry.replaced) "Replaced" else "Installed"
                    Text(
                        text = verb,
                        style = MaterialTheme.typography.bodySmall,
                        color = ObsidianTokens.TextSecondary,
                    )
                    for (warning in entry.warnings) {
                        Text(
                            text = "${warning.code}: ${warning.message}",
                            style = ObsidianMonoStyle,
                            color = ObsidianTokens.WarningText,
                        )
                    }
                }
                is ImportSummaryEntry.Failed -> {
                    Text(
                        text = "${entry.error.code}: ${entry.error.message}",
                        style = MaterialTheme.typography.bodySmall,
                        color = ObsidianTokens.ErrorText,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "Tap for details",
                        style = MaterialTheme.typography.bodySmall,
                        color = ObsidianTokens.TextSecondary,
                    )
                }
                is ImportSummaryEntry.Cancelled -> {
                    Text(
                        text = "Skipped",
                        style = MaterialTheme.typography.bodySmall,
                        color = ObsidianTokens.TextSecondary,
                    )
                }
            }
        }
        Spacer(modifier = Modifier.size(4.dp))
    }
}
