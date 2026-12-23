package com.izakfoster.vitro.ui.studio

import android.app.WallpaperManager
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.material3.adaptive.currentWindowAdaptiveInfo
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.window.core.layout.WindowSizeClass
import com.izakfoster.vitro.pkg.model.Manifest
import com.izakfoster.vitro.pkg.model.ParamSpec
import com.izakfoster.vitro.ui.studio.controls.ColorPickerSheet
import com.izakfoster.vitro.ui.studio.controls.ParamControls
import com.izakfoster.vitro.ui.theme.ObsidianMonoStyle
import com.izakfoster.vitro.ui.theme.ObsidianTokens
import com.izakfoster.vitro.ui.theme.VitroIcons
import com.izakfoster.vitro.ui.theme.obsidianGlass
import com.izakfoster.vitro.ui.theme.obsidianPill
import com.izakfoster.vitro.wallpaper.VitroWallpaperService
import kotlinx.coroutines.delay

/**
 * Adaptive Dark Obsidian Glass Studio screen hosting the live GL [PreviewSurface],
 * dynamic manifest controls, built-in preset chips, diagnostics HUD, Save Preset dialog,
 * and Set as Wallpaper flow (§5.1–5.3, §6.4, §7).
 */
@Composable
fun StudioScreen(
    viewModel: StudioViewModel,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    onLaunchWallpaperPicker: ((Context) -> Unit)? = null,
) {
    val context = LocalContext.current
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val windowSizeClass = currentWindowAdaptiveInfo().windowSizeClass
    val useSplitView = windowSizeClass.isWidthAtLeastBreakpoint(WindowSizeClass.WIDTH_DP_MEDIUM_LOWER_BOUND) ||
        !windowSizeClass.isHeightAtLeastBreakpoint(WindowSizeClass.HEIGHT_DP_MEDIUM_LOWER_BOUND)

    var colorPickerParamId by rememberSaveable { mutableStateOf<String?>(null) }
    var savePresetDialogOpen by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(viewModel, context, onLaunchWallpaperPicker) {
        viewModel.events.collect { event ->
            if (event is StudioEvent.LaunchWallpaperPicker) {
                if (onLaunchWallpaperPicker != null) {
                    onLaunchWallpaperPicker(context)
                } else {
                    defaultLaunchWallpaperPicker(context)
                }
            }
        }
    }

    LaunchedEffect(state.statusBanner) {
        val banner = state.statusBanner ?: return@LaunchedEffect
        if (!banner.isError) {
            delay(STATUS_BANNER_AUTO_DISMISS_MS)
            viewModel.dismissStatusBanner()
        }
    }

    val activeColorParam = remember(state.manifest, colorPickerParamId) {
        val pid = colorPickerParamId ?: return@remember null
        state.manifest?.params?.firstOrNull { it.id == pid } as? ParamSpec.ColorParam
    }

    if (useSplitView) {
        SplitStudioLayout(
            viewModel = viewModel,
            state = state,
            onBack = onBack,
            onOpenColorPicker = { colorPickerParamId = it.id },
            onOpenSavePreset = { savePresetDialogOpen = true },
            modifier = modifier,
        )
    } else {
        CompactStudioLayout(
            viewModel = viewModel,
            state = state,
            onBack = onBack,
            onOpenColorPicker = { colorPickerParamId = it.id },
            onOpenSavePreset = { savePresetDialogOpen = true },
            modifier = modifier,
        )
    }

    if (activeColorParam != null) {
        ColorPickerSheet(
            label = activeColorParam.label,
            initialHex = state.colorHex(activeColorParam),
            defaultHex = activeColorParam.default,
            onColorChanged = { hex -> viewModel.onColorParamChanged(activeColorParam.id, hex) },
            onDismiss = { colorPickerParamId = null },
        )
    }

    if (savePresetDialogOpen) {
        SavePresetDialog(
            initialName = state.sourcePresetName.orEmpty(),
            isSaving = state.isSavingPreset,
            onSave = { name ->
                savePresetDialogOpen = false
                viewModel.savePreset(name)
            },
            onDismiss = { savePresetDialogOpen = false },
        )
    }
}

@Composable
private fun CompactStudioLayout(
    viewModel: StudioViewModel,
    state: StudioState,
    onBack: () -> Unit,
    onOpenColorPicker: (ParamSpec.ColorParam) -> Unit,
    onOpenSavePreset: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var sheetExpanded by rememberSaveable { mutableStateOf(false) }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .background(ObsidianTokens.Canvas),
    ) {
        val maxSheetHeight = (maxHeight * 0.62f).coerceAtLeast(280.dp)

        // Unobstructed full-bleed GL preview surface.
        PreviewSurface(
            renderer = viewModel.previewRenderer,
            onResumeChanged = viewModel::onResumeChanged,
            modifier = Modifier.fillMaxSize(),
        )

        StudioPreviewChrome(
            viewModel = viewModel,
            state = state,
            onBack = onBack,
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding(),
        )

        if (state.isLoading) {
            LoadingOverlay(modifier = Modifier.align(Alignment.Center))
        } else if (state.loadError != null || state.manifest == null) {
            LoadErrorOverlay(
                message = state.loadError ?: "Package not found.",
                onBack = onBack,
                modifier = Modifier.align(Alignment.Center),
            )
        } else {
            val manifest = state.manifest
            CompactControlsSheet(
                manifest = manifest,
                state = state,
                expanded = sheetExpanded,
                maxHeight = maxSheetHeight,
                onToggleExpanded = { sheetExpanded = !sheetExpanded },
                onSetExpanded = { sheetExpanded = it },
                onResetAll = viewModel::resetAll,
                onSelectBuiltInPreset = viewModel::applyBuiltInPreset,
                onFloatChanged = viewModel::onFloatParamChanged,
                onOpenColorPicker = onOpenColorPicker,
                onBoolChanged = viewModel::onBoolParamChanged,
                onEnumChanged = viewModel::onEnumParamChanged,
                onResetParam = viewModel::resetParam,
                onExposureChanged = viewModel::onExposureChanged,
                onResetExposure = viewModel::resetExposure,
                onBloomIntensityChanged = viewModel::onBloomIntensityChanged,
                onResetBloomIntensity = viewModel::resetBloomIntensity,
                onBloomThresholdChanged = viewModel::onBloomThresholdChanged,
                onResetBloomThreshold = viewModel::resetBloomThreshold,
                onOpenSavePreset = onOpenSavePreset,
                onSetAsWallpaper = viewModel::setAsWallpaper,
                modifier = Modifier.align(Alignment.BottomCenter),
            )
        }
    }
}

@Composable
private fun SplitStudioLayout(
    viewModel: StudioViewModel,
    state: StudioState,
    onBack: () -> Unit,
    onOpenColorPicker: (ParamSpec.ColorParam) -> Unit,
    onOpenSavePreset: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxSize()
            .background(ObsidianTokens.Canvas),
    ) {
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight(),
        ) {
            PreviewSurface(
                renderer = viewModel.previewRenderer,
                onResumeChanged = viewModel::onResumeChanged,
                modifier = Modifier.fillMaxSize(),
            )
            StudioPreviewChrome(
                viewModel = viewModel,
                state = state,
                onBack = onBack,
                modifier = Modifier
                    .fillMaxSize()
                    .windowInsetsPadding(
                        WindowInsets.safeDrawing.only(WindowInsetsSides.Start + WindowInsetsSides.Vertical),
                    ),
            )
            if (state.isLoading) {
                LoadingOverlay(modifier = Modifier.align(Alignment.Center))
            } else if (state.loadError != null || state.manifest == null) {
                LoadErrorOverlay(
                    message = state.loadError ?: "Package not found.",
                    onBack = onBack,
                    modifier = Modifier.align(Alignment.Center),
                )
            }
        }

        VerticalDivider(thickness = 1.dp, color = ObsidianTokens.HairlineSubtle)

        Column(
            modifier = Modifier
                .width(372.dp)
                .fillMaxHeight()
                .background(ObsidianTokens.Canvas)
                .windowInsetsPadding(
                    WindowInsets.safeDrawing.only(WindowInsetsSides.End + WindowInsetsSides.Vertical),
                ),
        ) {
            ControlsHeaderRow(
                onResetAll = viewModel::resetAll,
                resetEnabled = state.manifest != null,
                trailing = null,
            )
            HorizontalDivider(thickness = 1.dp, color = ObsidianTokens.HairlineSubtle)

            val manifest = state.manifest
            if (manifest != null) {
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                ) {
                    ParamControls(
                        manifest = manifest,
                        state = state,
                        onSelectBuiltInPreset = viewModel::applyBuiltInPreset,
                        onFloatChanged = viewModel::onFloatParamChanged,
                        onOpenColorPicker = onOpenColorPicker,
                        onBoolChanged = viewModel::onBoolParamChanged,
                        onEnumChanged = viewModel::onEnumParamChanged,
                        onResetParam = viewModel::resetParam,
                        onExposureChanged = viewModel::onExposureChanged,
                        onResetExposure = viewModel::resetExposure,
                        onBloomIntensityChanged = viewModel::onBloomIntensityChanged,
                        onResetBloomIntensity = viewModel::resetBloomIntensity,
                        onBloomThresholdChanged = viewModel::onBloomThresholdChanged,
                        onResetBloomThreshold = viewModel::resetBloomThreshold,
                    )
                }
                HorizontalDivider(thickness = 1.dp, color = ObsidianTokens.HairlineSubtle)
                StudioActionFooter(
                    isApplyingWallpaper = state.isApplyingWallpaper,
                    onSavePreset = onOpenSavePreset,
                    onSetAsWallpaper = viewModel::setAsWallpaper,
                )
            } else {
                Box(modifier = Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun StudioPreviewChrome(
    viewModel: StudioViewModel,
    state: StudioState,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        StudioTopBar(
            title = state.manifest?.name ?: state.packageId,
            subtitle = state.sourcePresetName,
            diagnosticsVisible = state.diagnosticsVisible,
            isWakeSimulating = state.isWakeSimulating,
            isUnlockSimulating = state.isUnlockSimulating,
            onBack = onBack,
            onSimulateWake = viewModel::simulateWake,
            onSimulateUnlock = viewModel::simulateUnlock,
            onToggleDiagnostics = viewModel::toggleDiagnostics,
        )

        DiagnosticsOverlay(
            visible = state.diagnosticsVisible,
            statsFlow = viewModel.frameStats,
            effectiveTier = state.effectiveTier,
            governorReason = state.governorReason,
        )

        val banner = state.statusBanner
        if (banner != null) {
            StatusBannerPill(
                banner = banner,
                onDismiss = viewModel::dismissStatusBanner,
            )
        }
    }
}

@Composable
private fun StudioTopBar(
    title: String,
    subtitle: String?,
    diagnosticsVisible: Boolean,
    isWakeSimulating: Boolean,
    isUnlockSimulating: Boolean,
    onBack: () -> Unit,
    onSimulateWake: () -> Unit,
    onSimulateUnlock: () -> Unit,
    onToggleDiagnostics: () -> Unit,
) {
    val pillShape = RoundedCornerShape(12.dp)
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            modifier = Modifier
                .size(48.dp)
                .clickable(role = Role.Button, onClick = onBack),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .obsidianGlass(
                        shape = pillShape,
                        containerColor = ObsidianTokens.GlassScrim,
                        borderColor = ObsidianTokens.HairlineControl,
                        grainAlpha = 0.02f,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = VitroIcons.ArrowBack,
                    contentDescription = "Back",
                    tint = ObsidianTokens.TextPrimary,
                    modifier = Modifier.size(20.dp),
                )
            }
        }

        Column(
            modifier = Modifier
                .weight(1f)
                .heightIn(min = 40.dp)
                .obsidianGlass(
                    shape = pillShape,
                    containerColor = ObsidianTokens.GlassScrim,
                    borderColor = ObsidianTokens.HairlineSubtle,
                    grainAlpha = 0.02f,
                )
                .padding(horizontal = 12.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.Center,
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = ObsidianTokens.TextPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.labelMedium,
                    color = ObsidianTokens.TextSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        Box(
            modifier = Modifier
                .heightIn(min = 48.dp)
                .clickable(role = Role.Button, onClick = onSimulateWake)
                .testTag("studio_simulate_wake"),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                modifier = Modifier
                    .heightIn(min = 40.dp)
                    .obsidianPill(
                        selected = isWakeSimulating,
                        shape = pillShape,
                        restingColor = ObsidianTokens.GlassScrim,
                        restingBorderColor = ObsidianTokens.HairlineControl,
                    )
                    .padding(horizontal = 11.dp),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = VitroIcons.Wake,
                    contentDescription = "Simulate wake",
                    tint = if (isWakeSimulating) ObsidianTokens.TextPrimary else ObsidianTokens.TextSecondary,
                    modifier = Modifier.size(18.dp),
                )
            }
        }

        Box(
            modifier = Modifier
                .heightIn(min = 48.dp)
                .clickable(role = Role.Button, onClick = onSimulateUnlock)
                .testTag("studio_simulate_unlock"),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                modifier = Modifier
                    .heightIn(min = 40.dp)
                    .obsidianPill(
                        selected = isUnlockSimulating,
                        shape = pillShape,
                        restingColor = ObsidianTokens.GlassScrim,
                        restingBorderColor = ObsidianTokens.HairlineControl,
                    )
                    .padding(horizontal = 11.dp),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = VitroIcons.Unlock,
                    contentDescription = "Simulate unlock",
                    tint = if (isUnlockSimulating) ObsidianTokens.TextPrimary else ObsidianTokens.TextSecondary,
                    modifier = Modifier.size(18.dp),
                )
            }
        }

        Box(
            modifier = Modifier
                .heightIn(min = 48.dp)
                .clickable(role = Role.Button, onClick = onToggleDiagnostics)
                .testTag("studio_diagnostics_toggle")
                .semantics { contentDescription = "Toggle diagnostics" },
            contentAlignment = Alignment.Center,
        ) {
            Row(
                modifier = Modifier
                    .heightIn(min = 40.dp)
                    .obsidianPill(
                        selected = diagnosticsVisible,
                        shape = pillShape,
                        restingColor = ObsidianTokens.GlassScrim,
                        restingBorderColor = ObsidianTokens.HairlineControl,
                    )
                    .padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (diagnosticsVisible) {
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(ObsidianTokens.PrimaryCta),
                    )
                }
                Text(
                    text = "FPS",
                    style = ObsidianMonoStyle,
                    color = ObsidianTokens.TextPrimary,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }
    }
}

@Composable
private fun StatusBannerPill(
    banner: StudioStatusBanner,
    onDismiss: () -> Unit,
) {
    val shape = RoundedCornerShape(10.dp)
    val borderColor = if (banner.isError) ObsidianTokens.Error else ObsidianTokens.HairlineBorderStrong
    val textColor = if (banner.isError) ObsidianTokens.ErrorText else ObsidianTokens.TextPrimary
    Row(
        modifier = Modifier
            .obsidianGlass(
                shape = shape,
                containerColor = ObsidianTokens.GlassScrim,
                borderColor = borderColor,
            )
            .clickable(role = Role.Button, onClick = onDismiss)
            .heightIn(min = 48.dp)
            .padding(horizontal = 12.dp, vertical = 8.dp)
            .testTag("studio_status_banner"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = banner.message,
            style = MaterialTheme.typography.bodySmall,
            color = textColor,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun CompactControlsSheet(
    manifest: Manifest,
    state: StudioState,
    expanded: Boolean,
    maxHeight: androidx.compose.ui.unit.Dp,
    onToggleExpanded: () -> Unit,
    onSetExpanded: (Boolean) -> Unit,
    onResetAll: () -> Unit,
    onSelectBuiltInPreset: (String) -> Unit,
    onFloatChanged: (String, Float) -> Unit,
    onOpenColorPicker: (ParamSpec.ColorParam) -> Unit,
    onBoolChanged: (String, Boolean) -> Unit,
    onEnumChanged: (String, String) -> Unit,
    onResetParam: (String) -> Unit,
    onExposureChanged: (Float) -> Unit,
    onResetExposure: () -> Unit,
    onBloomIntensityChanged: (Float) -> Unit,
    onResetBloomIntensity: () -> Unit,
    onBloomThresholdChanged: (Float) -> Unit,
    onResetBloomThreshold: () -> Unit,
    onOpenSavePreset: () -> Unit,
    onSetAsWallpaper: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var cumulativeDrag by remember { mutableFloatStateOf(0f) }
    val sheetShape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp)

    Column(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(max = maxHeight)
            .obsidianGlass(
                shape = sheetShape,
                containerColor = Color(0xF509090B),
                borderColor = ObsidianTokens.HairlineControl,
                grainAlpha = 0.02f,
            )
            .navigationBarsPadding(),
    ) {
        // Collapsible drag / tap handle area
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .pointerInput(expanded) {
                    detectVerticalDragGestures(
                        onDragStart = { cumulativeDrag = 0f },
                        onVerticalDrag = { _, dragAmount ->
                            cumulativeDrag += dragAmount
                            if (cumulativeDrag < -40f && !expanded) {
                                onSetExpanded(true)
                                cumulativeDrag = 0f
                            } else if (cumulativeDrag > 40f && expanded) {
                                onSetExpanded(false)
                                cumulativeDrag = 0f
                            }
                        },
                    )
                },
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier
                        .width(36.dp)
                        .height(4.dp)
                        .clip(RoundedCornerShape(2.dp))
                        .background(ObsidianTokens.HairlineControl),
                )
            }
            ControlsHeaderRow(
                onResetAll = onResetAll,
                resetEnabled = true,
                trailing = {
                    IconButton(
                        onClick = onToggleExpanded,
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("studio_sheet_toggle"),
                    ) {
                        Icon(
                            imageVector = if (expanded) VitroIcons.ChevronDown else VitroIcons.ChevronUp,
                            contentDescription = if (expanded) "Collapse controls" else "Expand controls",
                            tint = ObsidianTokens.TextPrimary,
                        )
                    }
                },
            )
        }

        if (expanded) {
            HorizontalDivider(thickness = 1.dp, color = ObsidianTokens.HairlineSubtle)
            Column(
                modifier = Modifier
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 14.dp),
            ) {
                ParamControls(
                    manifest = manifest,
                    state = state,
                    onSelectBuiltInPreset = onSelectBuiltInPreset,
                    onFloatChanged = onFloatChanged,
                    onOpenColorPicker = onOpenColorPicker,
                    onBoolChanged = onBoolChanged,
                    onEnumChanged = onEnumChanged,
                    onResetParam = onResetParam,
                    onExposureChanged = onExposureChanged,
                    onResetExposure = onResetExposure,
                    onBloomIntensityChanged = onBloomIntensityChanged,
                    onResetBloomIntensity = onResetBloomIntensity,
                    onBloomThresholdChanged = onBloomThresholdChanged,
                    onResetBloomThreshold = onResetBloomThreshold,
                )
            }
        }

        HorizontalDivider(thickness = 1.dp, color = ObsidianTokens.HairlineSubtle)
        StudioActionFooter(
            isApplyingWallpaper = state.isApplyingWallpaper,
            onSavePreset = onOpenSavePreset,
            onSetAsWallpaper = onSetAsWallpaper,
        )
    }
}

@Composable
private fun ControlsHeaderRow(
    onResetAll: () -> Unit,
    resetEnabled: Boolean,
    trailing: (@Composable () -> Unit)?,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = if (trailing == null) 8.dp else 4.dp, top = 2.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "Controls",
            style = MaterialTheme.typography.titleMedium,
            color = ObsidianTokens.TextPrimary,
            modifier = Modifier.weight(1f),
        )
        TextButton(
            onClick = onResetAll,
            enabled = resetEnabled,
            modifier = Modifier
                .heightIn(min = 48.dp)
                .testTag("studio_reset_all"),
        ) {
            Text(
                text = "Reset all",
                style = MaterialTheme.typography.labelLarge,
                color = if (resetEnabled) ObsidianTokens.TextSecondary else ObsidianTokens.TextMuted,
            )
        }
        trailing?.invoke()
    }
}

@Composable
private fun StudioActionFooter(
    isApplyingWallpaper: Boolean,
    onSavePreset: () -> Unit,
    onSetAsWallpaper: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        OutlinedButton(
            onClick = onSavePreset,
            shape = RoundedCornerShape(10.dp),
            colors = ButtonDefaults.outlinedButtonColors(
                containerColor = ObsidianTokens.SurfaceElevated,
                contentColor = ObsidianTokens.TextPrimary,
            ),
            border = BorderStroke(1.dp, ObsidianTokens.HairlineControl),
            modifier = Modifier
                .weight(1f)
                .heightIn(min = 48.dp)
                .testTag("studio_save_preset"),
        ) {
            Text(
                text = "Save preset",
                style = MaterialTheme.typography.labelLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Button(
            onClick = onSetAsWallpaper,
            enabled = !isApplyingWallpaper,
            shape = RoundedCornerShape(10.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = ObsidianTokens.PrimaryCta,
                contentColor = ObsidianTokens.OnPrimaryCta,
                disabledContainerColor = ObsidianTokens.SurfaceElevated,
                disabledContentColor = ObsidianTokens.TextMuted,
            ),
            modifier = Modifier
                .weight(1.25f)
                .heightIn(min = 48.dp)
                .testTag("studio_set_wallpaper"),
        ) {
            Text(
                text = if (isApplyingWallpaper) "Applying..." else "Set as wallpaper",
                style = MaterialTheme.typography.labelLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun LoadingOverlay(modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .obsidianGlass(
                shape = RoundedCornerShape(14.dp),
                containerColor = ObsidianTokens.GlassScrim,
                borderColor = ObsidianTokens.HairlineControl,
            )
            .padding(20.dp),
    ) {
        CircularProgressIndicator(
            color = ObsidianTokens.TextPrimary,
            strokeWidth = 2.dp,
            modifier = Modifier.size(24.dp),
        )
    }
}

@Composable
private fun LoadErrorOverlay(
    message: String,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .padding(horizontal = 24.dp)
            .obsidianGlass(
                shape = RoundedCornerShape(14.dp),
                containerColor = ObsidianTokens.GlassScrim,
                borderColor = ObsidianTokens.HairlineBorderStrong,
            )
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = message,
            style = MaterialTheme.typography.bodyMedium,
            color = ObsidianTokens.TextPrimary,
        )
        OutlinedButton(
            onClick = onBack,
            shape = RoundedCornerShape(10.dp),
            colors = ButtonDefaults.outlinedButtonColors(
                containerColor = ObsidianTokens.SurfaceElevated,
                contentColor = ObsidianTokens.TextPrimary,
            ),
            border = BorderStroke(1.dp, ObsidianTokens.HairlineControl),
            modifier = Modifier.heightIn(min = 48.dp),
        ) {
            Text(
                text = "Back to library",
                color = ObsidianTokens.TextPrimary,
            )
        }
    }
}

@Composable
private fun SavePresetDialog(
    initialName: String,
    isSaving: Boolean,
    onSave: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var name by rememberSaveable { mutableStateOf(initialName) }
    var error by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = ObsidianTokens.Surface,
        titleContentColor = ObsidianTokens.TextPrimary,
        textContentColor = ObsidianTokens.TextSecondary,
        shape = RoundedCornerShape(20.dp),
        title = {
            Text(
                text = "Save preset",
                style = MaterialTheme.typography.headlineSmall,
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "Store the current parameters and Engine settings as a reusable preset.",
                    style = MaterialTheme.typography.bodySmall,
                    color = ObsidianTokens.TextSecondary,
                )
                OutlinedTextField(
                    value = name,
                    onValueChange = {
                        name = it
                        error = null
                    },
                    label = { Text("Preset name") },
                    singleLine = true,
                    isError = error != null,
                    supportingText = error?.let { msg ->
                        {
                            Text(
                                text = msg,
                                color = ObsidianTokens.ErrorText,
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    },
                    shape = RoundedCornerShape(10.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedContainerColor = ObsidianTokens.ControlTrack,
                        unfocusedContainerColor = ObsidianTokens.ControlTrack,
                        focusedBorderColor = ObsidianTokens.HairlineBorderStrong,
                        unfocusedBorderColor = ObsidianTokens.HairlineControl,
                        errorBorderColor = ObsidianTokens.Error,
                        focusedTextColor = ObsidianTokens.TextPrimary,
                        unfocusedTextColor = ObsidianTokens.TextPrimary,
                        focusedLabelColor = ObsidianTokens.TextSecondary,
                        unfocusedLabelColor = ObsidianTokens.TextSecondary,
                        cursorColor = ObsidianTokens.TextPrimary,
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("save_preset_name_input"),
                )
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text(text = "Cancel", color = ObsidianTokens.TextSecondary)
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val trimmed = name.trim()
                    when {
                        trimmed.isEmpty() -> error = "Enter a preset name."
                        trimmed.length > StudioViewModel.MAX_PRESET_NAME_LENGTH -> {
                            error = "Use ${StudioViewModel.MAX_PRESET_NAME_LENGTH} characters or fewer."
                        }
                        else -> onSave(trimmed)
                    }
                },
                enabled = !isSaving,
                shape = RoundedCornerShape(10.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = ObsidianTokens.PrimaryCta,
                    contentColor = ObsidianTokens.OnPrimaryCta,
                    disabledContainerColor = ObsidianTokens.SurfaceElevated,
                    disabledContentColor = ObsidianTokens.TextMuted,
                ),
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .testTag("save_preset_confirm"),
            ) {
                Text(text = "Save")
            }
        },
    )
}

internal fun defaultLaunchWallpaperPicker(context: Context) {
    val component = ComponentName(context, VitroWallpaperService::class.java)
    val targeted = Intent(WallpaperManager.ACTION_CHANGE_LIVE_WALLPAPER).apply {
        putExtra(WallpaperManager.EXTRA_LIVE_WALLPAPER_COMPONENT, component)
    }
    try {
        context.startActivity(targeted)
    } catch (_: ActivityNotFoundException) {
        try {
            context.startActivity(Intent(WallpaperManager.ACTION_LIVE_WALLPAPER_CHOOSER))
        } catch (_: Throwable) {
            // Best-effort fallback when no live wallpaper chooser activity exists.
        }
    }
}

private const val STATUS_BANNER_AUTO_DISMISS_MS: Long = 2_800L
