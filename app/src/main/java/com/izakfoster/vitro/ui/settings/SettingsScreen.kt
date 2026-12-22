package com.izakfoster.vitro.ui.settings

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.izakfoster.vitro.BuildConfig
import com.izakfoster.vitro.R
import com.izakfoster.vitro.gl.TierProfile
import com.izakfoster.vitro.pkg.PackageStore
import com.izakfoster.vitro.pkg.model.InstalledPackage
import com.izakfoster.vitro.signals.PowerSource
import com.izakfoster.vitro.ui.common.DeleteConfirmDialog
import com.izakfoster.vitro.ui.theme.ObsidianMonoStyle
import com.izakfoster.vitro.ui.theme.ObsidianTokens
import com.izakfoster.vitro.ui.theme.VitroIcons
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

@Composable
fun SettingsScreen(
    viewModel: SettingsViewModel,
    packageStore: PackageStore,
    horizontalPadding: Dp,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }

    var pendingExportPackage by remember { mutableStateOf<InstalledPackage?>(null) }

    val exportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/octet-stream"),
    ) { targetUri: Uri? ->
        val pkg = pendingExportPackage
        pendingExportPackage = null
        if (targetUri != null && pkg != null) {
            scope.launch {
                val ok = withContext(Dispatchers.IO) {
                    try {
                        context.contentResolver.openOutputStream(targetUri)?.use { out ->
                            packageStore.exportPackage(pkg.id, out)
                        } ?: false
                    } catch (_: Throwable) {
                        false
                    }
                }
                viewModel.showMessage(
                    if (ok) "Exported ${pkg.manifest.name}" else "Export failed",
                )
            }
        }
    }

    // Observe battery, power-saver, and thermal state while Settings is open.
    DisposableEffect(context) {
        val powerSource = PowerSource(context) { snapshot ->
            viewModel.updatePowerSnapshot(snapshot)
        }
        powerSource.start()
        onDispose { powerSource.close() }
    }

    LaunchedEffect(state.snackbarMessage) {
        val msg = state.snackbarMessage ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(msg)
        viewModel.clearSnackbar()
    }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        containerColor = ObsidianTokens.Canvas,
        contentWindowInsets = WindowInsets.safeDrawing,
        snackbarHost = { SnackbarHost(snackbarHostState) },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 680.dp)
                    .padding(start = (horizontalPadding - 8.dp).coerceAtLeast(8.dp), end = horizontalPadding)
                    .padding(top = 8.dp, bottom = 8.dp),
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
                Text(
                    text = stringResource(R.string.settings_title),
                    style = MaterialTheme.typography.headlineMedium,
                    color = ObsidianTokens.TextPrimary,
                    modifier = Modifier.padding(start = 4.dp),
                )
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .widthIn(max = 680.dp)
                        .padding(horizontal = horizontalPadding)
                        .padding(bottom = 32.dp),
                ) {
                    SectionHeading("Performance")
                    TierSelector(
                        selectedTier = state.settings.tier,
                        onSelectTier = viewModel::setTier,
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = tierDescription(state.settings.tier),
                        style = MaterialTheme.typography.bodySmall,
                        color = ObsidianTokens.TextSecondary,
                    )

                    Spacer(modifier = Modifier.height(12.dp))
                    SwitchRow(
                        title = "Auto battery saver",
                        subtitle = "Drop to Battery tier at or below 20% charge or when power saver is enabled.",
                        checked = state.settings.autoBattery,
                        onCheckedChange = viewModel::setAutoBattery,
                    )

                    val governorReason = state.powerDecision.reason
                    if (!governorReason.isNullOrBlank()) {
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "Active limit: $governorReason (${tierLabel(state.powerDecision.effectiveTier)} tier)",
                            style = MaterialTheme.typography.bodySmall,
                            color = ObsidianTokens.WarningText,
                        )
                    }

                    HorizontalDivider(
                        modifier = Modifier.padding(vertical = 20.dp),
                        color = ObsidianTokens.HairlineBorder,
                    )

                    SectionHeading("Motion and input")
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "Gyroscope sensitivity",
                            style = MaterialTheme.typography.titleSmall,
                            color = ObsidianTokens.TextPrimary,
                        )
                        Text(
                            text = String.format(Locale.US, "%.2f", state.settings.gyroSensitivity),
                            style = ObsidianMonoStyle,
                            color = ObsidianTokens.TextSecondary,
                        )
                    }
                    Slider(
                        value = state.settings.gyroSensitivity,
                        onValueChange = { viewModel.setGyroSensitivity(it, immediate = false) },
                        onValueChangeFinished = {
                            viewModel.setGyroSensitivity(
                                state.settings.gyroSensitivity,
                                immediate = true,
                            )
                        },
                        valueRange = SettingsViewModel.MIN_GYRO_SENSITIVITY..SettingsViewModel.MAX_GYRO_SENSITIVITY,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp),
                        colors = SliderDefaults.colors(
                            thumbColor = ObsidianTokens.TextPrimary,
                            activeTrackColor = ObsidianTokens.TextPrimary,
                            inactiveTrackColor = ObsidianTokens.SurfaceElevated,
                        ),
                    )

                    Spacer(modifier = Modifier.height(8.dp))
                    SwitchRow(
                        title = "Launcher scroll",
                        subtitle = "Pass home-screen page offsets into shaders that respond to horizontal scrolling.",
                        checked = state.settings.launcherScroll,
                        onCheckedChange = viewModel::setLauncherScroll,
                    )

                    HorizontalDivider(
                        modifier = Modifier.padding(vertical = 20.dp),
                        color = ObsidianTokens.HairlineBorder,
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        SectionHeading("Storage")
                        Text(
                            text = SettingsViewModel.formatBytes(state.totalStorageBytes),
                            style = ObsidianMonoStyle,
                            color = ObsidianTokens.TextSecondary,
                        )
                    }

                    if (state.packages.isEmpty()) {
                        Text(
                            text = "No installed packages.",
                            style = MaterialTheme.typography.bodySmall,
                            color = ObsidianTokens.TextSecondary,
                            modifier = Modifier.padding(vertical = 8.dp),
                        )
                    } else {
                        for (pkg in state.packages) {
                            StoragePackageRow(
                                pkg = pkg,
                                isActive = state.activePackageId == pkg.id,
                                onExport = {
                                    pendingExportPackage = pkg
                                    exportLauncher.launch("${pkg.id}.vtr")
                                },
                                onDelete = { viewModel.requestDeletePackage(pkg) },
                            )
                            HorizontalDivider(color = ObsidianTokens.HairlineBorder)
                        }
                    }

                    Spacer(modifier = Modifier.height(24.dp))
                    SectionHeading("About")
                    AboutRow("Version", "Vitro ${BuildConfig.VERSION_NAME}")
                    AboutRow("GL renderer", state.glRenderer ?: "Unavailable until a shader runs")
                    state.hdrFormat?.let { hdr ->
                        AboutRow("HDR target", hdr)
                    }
                }
            }
        }
    }

    state.pendingDeletePackage?.let { pkg ->
        DeleteConfirmDialog(
            pkg = pkg,
            isActiveWallpaper = state.activePackageId == pkg.id,
            onConfirm = viewModel::confirmDeletePackage,
            onDismiss = viewModel::dismissDeletePackage,
        )
    }
}

@Composable
private fun SectionHeading(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleMedium,
        color = ObsidianTokens.TextPrimary,
        modifier = Modifier.padding(bottom = 10.dp),
    )
}

@Composable
private fun TierSelector(
    selectedTier: TierProfile,
    onSelectTier: (TierProfile) -> Unit,
) {
    val shape = RoundedCornerShape(10.dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(ObsidianTokens.Surface, shape)
            .border(1.dp, ObsidianTokens.HairlineBorder, shape)
            .selectableGroup()
            .padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        for (tier in TierProfile.entries) {
            val selected = tier == selectedTier
            Box(
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 48.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(
                        if (selected) ObsidianTokens.TextPrimary else Color.Transparent,
                        RoundedCornerShape(8.dp),
                    )
                    .selectable(
                        selected = selected,
                        role = Role.RadioButton,
                        onClick = { onSelectTier(tier) },
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = tierLabel(tier),
                    style = MaterialTheme.typography.labelLarge,
                    color = if (selected) ObsidianTokens.Canvas else ObsidianTokens.TextSecondary,
                )
            }
        }
    }
}

@Composable
private fun SwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .toggleable(
                value = checked,
                role = Role.Switch,
                onValueChange = onCheckedChange,
            )
            .heightIn(min = 56.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = ObsidianTokens.TextPrimary,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = ObsidianTokens.TextSecondary,
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = null,
            colors = SwitchDefaults.colors(
                checkedThumbColor = ObsidianTokens.Canvas,
                checkedTrackColor = ObsidianTokens.TextPrimary,
                uncheckedThumbColor = ObsidianTokens.TextSecondary,
                uncheckedTrackColor = ObsidianTokens.SurfaceElevated,
                uncheckedBorderColor = ObsidianTokens.HairlineBorderStrong,
            ),
        )
    }
}

@Composable
private fun StoragePackageRow(
    pkg: InstalledPackage,
    isActive: Boolean,
    onExport: () -> Unit,
    onDelete: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
            Text(
                text = if (isActive) "${pkg.manifest.name} (Active)" else pkg.manifest.name,
                style = MaterialTheme.typography.titleSmall,
                color = ObsidianTokens.TextPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = "v${pkg.manifest.version}  ${SettingsViewModel.formatBytes(pkg.sizeBytes)}",
                style = ObsidianMonoStyle,
                color = ObsidianTokens.TextSecondary,
            )
        }
        IconButton(
            onClick = onExport,
            modifier = Modifier.size(48.dp),
        ) {
            Icon(
                imageVector = VitroIcons.Export,
                contentDescription = "Export ${pkg.manifest.name}",
                tint = ObsidianTokens.TextPrimary,
                modifier = Modifier.size(20.dp),
            )
        }
        IconButton(
            onClick = onDelete,
            modifier = Modifier.size(48.dp),
        ) {
            Icon(
                imageVector = VitroIcons.Delete,
                contentDescription = "Delete ${pkg.manifest.name}",
                tint = ObsidianTokens.ErrorText,
                modifier = Modifier.size(20.dp),
            )
        }
    }
}

@Composable
private fun AboutRow(label: String, value: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp),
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

private fun tierLabel(tier: TierProfile): String = when (tier) {
    TierProfile.BATTERY -> "Battery"
    TierProfile.BALANCED -> "Balanced"
    TierProfile.ULTRA -> "Ultra"
}

private fun tierDescription(tier: TierProfile): String = when (tier) {
    TierProfile.BATTERY -> "0.55x resolution scale, 30 FPS cap, 3 bloom levels."
    TierProfile.BALANCED -> "0.75x resolution scale, 60 FPS cap, 5 bloom levels."
    TierProfile.ULTRA -> "1.00x resolution scale, 60 FPS cap, 6 bloom levels."
}
