package com.izakfoster.vitro.ui.studio

import android.app.WallpaperManager
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.izakfoster.vitro.pkg.model.Manifest
import com.izakfoster.vitro.pkg.model.ParamSpec
import com.izakfoster.vitro.ui.studio.controls.ActiveControlStage
import com.izakfoster.vitro.ui.studio.controls.ColorPickerSheet
import com.izakfoster.vitro.ui.studio.controls.ParameterWheelStrip
import com.izakfoster.vitro.ui.studio.controls.StudioControlItem
import com.izakfoster.vitro.ui.studio.controls.buildStudioControlItems
import com.izakfoster.vitro.ui.studio.controls.defaultStudioControlId
import com.izakfoster.vitro.ui.theme.ObsidianMonoStyle
import com.izakfoster.vitro.ui.theme.ObsidianTokens
import com.izakfoster.vitro.ui.theme.VitroIcons
import com.izakfoster.vitro.ui.theme.obsidianGlass
import com.izakfoster.vitro.ui.theme.obsidianGlassChrome
import com.izakfoster.vitro.wallpaper.VitroWallpaperService
import kotlinx.coroutines.delay

/**
 * Full-screen edge-to-edge Studio screen hosting the live GL [PreviewSurface] across 100% of the
 * viewport with minimal floating glass top controls and a compact 3-row translucent glass bottom
 * dock (Lightroom-style) for both portrait and landscape phones and tablets.
 */
@Composable
fun StudioScreen(
    viewModel: StudioViewModel,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    onLaunchWallpaperPicker: ((Context) -> Unit)? = null,
) {
    val context = LocalContext.current
    val view = LocalView.current
    val configuration = LocalConfiguration.current
    val currentDisplayId = resolveAuthoritativeDisplayId(
        attachedViewDisplayId = runCatching { view.display?.displayId }.getOrNull(),
        isViewAttached = view.isAttachedToWindow,
        contextDisplayId = runCatching { context.display.displayId }.getOrNull(),
    )
    LaunchedEffect(viewModel, configuration, currentDisplayId) {
        val resolvedDisplayId = resolveAuthoritativeDisplayId(
            attachedViewDisplayId = runCatching { view.display?.displayId }.getOrNull(),
            isViewAttached = view.isAttachedToWindow,
            contextDisplayId = runCatching { context.display.displayId }.getOrNull(),
        )
        if (resolvedDisplayId != null) {
            viewModel.onDisplayChanged(resolvedDisplayId)
        }
    }
    val state by viewModel.uiState.collectAsStateWithLifecycle()

    var colorPickerParamId by rememberSaveable { mutableStateOf<String?>(null) }
    var savePresetDialogOpen by rememberSaveable { mutableStateOf(false) }
    var hudVisible by rememberSaveable { mutableStateOf(true) }
    var selectedControlId by rememberSaveable(state.packageId) { mutableStateOf<String?>(null) }
    var isSliderDragging by remember { mutableStateOf(false) }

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

    val controlItems = remember(state.manifest) {
        state.manifest?.let { buildStudioControlItems(it) }.orEmpty()
    }

    val effectiveSelectedItem = remember(controlItems, selectedControlId, state.manifest) {
        if (controlItems.isEmpty()) {
            null
        } else {
            val requested = selectedControlId
            controlItems.firstOrNull { it.id == requested }
                ?: state.manifest?.let { manifest ->
                    val defaultId = defaultStudioControlId(manifest)
                    controlItems.firstOrNull { it.id == defaultId }
                }
                ?: controlItems.first()
        }
    }

    LaunchedEffect(effectiveSelectedItem?.id, hudVisible) {
        if (!hudVisible) {
            isSliderDragging = false
        }
    }

    val chromeAlpha by animateFloatAsState(
        targetValue = if (isSliderDragging) SLIDER_GHOST_ALPHA else 1.0f,
        animationSpec = tween(
            durationMillis = SLIDER_GHOST_ANIM_MS,
            easing = FastOutSlowInEasing,
        ),
        label = "StudioSliderGhostChromeAlpha",
    )

    val activeColorParam = remember(state.manifest, colorPickerParamId) {
        val pid = colorPickerParamId ?: return@remember null
        state.manifest?.params?.firstOrNull { it.id == pid } as? ParamSpec.ColorParam
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(ObsidianTokens.Canvas),
    ) {
        // 1. 100% full-screen edge-to-edge live GL wallpaper preview (never split or squished).
        PreviewSurface(
            renderer = viewModel.previewRenderer,
            onResumeChanged = viewModel::onResumeChanged,
            modifier = Modifier.fillMaxSize(),
            onDisplayChanged = viewModel::onDisplayChanged,
        )

        // 2. Background canvas tap catcher to toggle HUD visibility for unobstructed inspection.
        Box(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(Unit) {
                    detectTapGestures(
                        onTap = {
                            isSliderDragging = false
                            hudVisible = !hudVisible
                        },
                    )
                }
                .then(
                    if (!hudVisible) {
                        Modifier.semantics {
                            contentDescription = "Show controls"
                            onClick(label = "Show controls") {
                                hudVisible = true
                                true
                            }
                        }
                    } else {
                        Modifier
                    },
                )
                .testTag("studio_canvas_tap_target"),
        )

        // 3. Minimal floating top bar + FPS overlay + status banner.
        AnimatedVisibility(
            visible = hudVisible,
            enter = fadeIn(tween(HUD_SHOW_ANIM_MS, easing = FastOutSlowInEasing)) +
                slideInVertically(tween(HUD_SHOW_ANIM_MS, easing = FastOutSlowInEasing)) { -it / 3 },
            exit = fadeOut(tween(HUD_HIDE_ANIM_MS, easing = FastOutSlowInEasing)) +
                slideOutVertically(tween(HUD_HIDE_ANIM_MS, easing = FastOutSlowInEasing)) { -it / 3 },
            modifier = Modifier
                .align(Alignment.TopStart)
                .fillMaxWidth()
                .windowInsetsPadding(
                    WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal),
                )
                .graphicsLayer { alpha = chromeAlpha },
        ) {
            StudioFloatingTopChrome(
                viewModel = viewModel,
                state = state,
                onBack = onBack,
                onHideHud = {
                    isSliderDragging = false
                    hudVisible = false
                },
            )
        }

        // 4. Centered loading / error overlays when package is unavailable.
        if (state.isLoading) {
            LoadingOverlay(modifier = Modifier.align(Alignment.Center))
        } else if (state.loadError != null || state.manifest == null) {
            LoadErrorOverlay(
                message = state.loadError ?: "Package not found.",
                onBack = onBack,
                modifier = Modifier.align(Alignment.Center),
            )
        }

        // 5. Compact translucent floating glass bottom dock (Lightroom style).
        val manifest = state.manifest
        val selectedItem = effectiveSelectedItem
        AnimatedVisibility(
            visible = hudVisible && !state.isLoading && state.loadError == null && manifest != null && selectedItem != null,
            enter = fadeIn(tween(HUD_SHOW_ANIM_MS, easing = FastOutSlowInEasing)) +
                slideInVertically(tween(HUD_SHOW_ANIM_MS, easing = FastOutSlowInEasing)) { it / 3 },
            exit = fadeOut(tween(HUD_HIDE_ANIM_MS, easing = FastOutSlowInEasing)) +
                slideOutVertically(tween(HUD_HIDE_ANIM_MS, easing = FastOutSlowInEasing)) { it / 3 },
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .windowInsetsPadding(
                    WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal),
                )
                .padding(horizontal = 12.dp, vertical = 10.dp)
                .widthIn(max = 600.dp)
                .fillMaxWidth(),
        ) {
            if (manifest != null && selectedItem != null) {
                FloatingGlassBottomDock(
                    manifest = manifest,
                    state = state,
                    controlItems = controlItems,
                    selectedItem = selectedItem,
                    chromeAlpha = { chromeAlpha },
                    onSelectControl = { item ->
                        isSliderDragging = false
                        selectedControlId = item.id
                    },
                    onSliderDragStateChanged = { dragging ->
                        isSliderDragging = dragging
                    },
                    onSelectBuiltInPreset = viewModel::applyBuiltInPreset,
                    onSelectUserPreset = viewModel::applyUserPreset,
                    onResetAll = viewModel::resetAll,
                    onFloatChanged = viewModel::onFloatParamChanged,
                    onOpenColorPicker = { colorPickerParamId = it.id },
                    onBoolChanged = viewModel::onBoolParamChanged,
                    onEnumChanged = viewModel::onEnumParamChanged,
                    onResetParam = viewModel::resetParam,
                    onExposureChanged = viewModel::onExposureChanged,
                    onResetExposure = viewModel::resetExposure,
                    onBloomIntensityChanged = viewModel::onBloomIntensityChanged,
                    onResetBloomIntensity = viewModel::resetBloomIntensity,
                    onBloomThresholdChanged = viewModel::onBloomThresholdChanged,
                    onResetBloomThreshold = viewModel::resetBloomThreshold,
                    onOpenSavePreset = { savePresetDialogOpen = true },
                    onSetAsWallpaper = viewModel::setAsWallpaper,
                )
            }
        }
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
private fun StudioFloatingTopChrome(
    viewModel: StudioViewModel,
    state: StudioState,
    onBack: () -> Unit,
    onHideHud: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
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
            onHideHud = onHideHud,
        )

        DiagnosticsOverlay(
            visible = state.diagnosticsVisible,
            statsFlow = viewModel.frameStats,
            thermalStatus = state.thermalStatus,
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
    onHideHud: () -> Unit,
) {
    val pillShape = RoundedCornerShape(14.dp)
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        // Back button pill
        GlassIconPillButton(
            onClick = onBack,
            selected = false,
            pillShape = pillShape,
            contentDescription = "Back",
        ) {
            Icon(
                imageVector = VitroIcons.ArrowBack,
                contentDescription = null,
                tint = ObsidianTokens.TextPrimary,
                modifier = Modifier.size(19.dp),
            )
        }

        // Package title (+ optional active preset subtitle) pill
        Column(
            modifier = Modifier
                .weight(1f)
                .heightIn(min = 38.dp)
                .clip(pillShape)
                .background(TopPillBg, pillShape)
                .border(1.dp, TopPillBorder, pillShape)
                .pointerInput(Unit) { detectTapGestures { } }
                .padding(horizontal = 12.dp, vertical = 5.dp),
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

        // Simulate wake pill
        GlassIconPillButton(
            onClick = onSimulateWake,
            selected = isWakeSimulating,
            pillShape = pillShape,
            contentDescription = "Simulate wake",
            modifier = Modifier.testTag("studio_simulate_wake"),
        ) {
            Icon(
                imageVector = VitroIcons.Wake,
                contentDescription = null,
                tint = if (isWakeSimulating) ObsidianTokens.TextPrimary else TopIconRestingTint,
                modifier = Modifier.size(17.dp),
            )
        }

        // Simulate unlock / lock toggle pill
        GlassIconPillButton(
            onClick = onSimulateUnlock,
            selected = isUnlockSimulating,
            pillShape = pillShape,
            contentDescription = "Simulate unlock",
            modifier = Modifier.testTag("studio_simulate_unlock"),
        ) {
            Icon(
                imageVector = VitroIcons.Unlock,
                contentDescription = null,
                tint = if (isUnlockSimulating) ObsidianTokens.TextPrimary else TopIconRestingTint,
                modifier = Modifier.size(17.dp),
            )
        }

        // FPS diagnostics toggle pill
        Box(
            modifier = Modifier
                .heightIn(min = 44.dp)
                .clickable(role = Role.Button, onClick = onToggleDiagnostics)
                .testTag("studio_diagnostics_toggle")
                .semantics { contentDescription = "Toggle diagnostics" },
            contentAlignment = Alignment.Center,
        ) {
            Row(
                modifier = Modifier
                    .height(38.dp)
                    .clip(pillShape)
                    .background(if (diagnosticsVisible) TopPillSelectedBg else TopPillBg, pillShape)
                    .border(
                        width = 1.dp,
                        color = if (diagnosticsVisible) TopPillSelectedBorder else TopPillBorder,
                        shape = pillShape,
                    )
                    .padding(horizontal = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                if (diagnosticsVisible) {
                    Box(
                        modifier = Modifier
                            .size(5.dp)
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

        // Hide/Show HUD eye icon pill
        GlassIconPillButton(
            onClick = onHideHud,
            selected = false,
            pillShape = pillShape,
            contentDescription = "Hide controls",
            modifier = Modifier.testTag("studio_hud_toggle"),
        ) {
            Icon(
                imageVector = VitroIcons.Eye,
                contentDescription = null,
                tint = TopIconRestingTint,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

@Composable
private fun GlassIconPillButton(
    onClick: () -> Unit,
    selected: Boolean,
    pillShape: RoundedCornerShape,
    contentDescription: String,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    Box(
        modifier = modifier
            .heightIn(min = 44.dp)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { this.contentDescription = contentDescription },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .size(38.dp)
                .clip(pillShape)
                .background(if (selected) TopPillSelectedBg else TopPillBg, pillShape)
                .border(
                    width = 1.dp,
                    color = if (selected) TopPillSelectedBorder else TopPillBorder,
                    shape = pillShape,
                ),
            contentAlignment = Alignment.Center,
        ) {
            content()
        }
    }
}

@Composable
private fun FloatingGlassBottomDock(
    manifest: Manifest,
    state: StudioState,
    controlItems: List<StudioControlItem>,
    selectedItem: StudioControlItem,
    chromeAlpha: () -> Float,
    onSelectControl: (StudioControlItem) -> Unit,
    onSliderDragStateChanged: (Boolean) -> Unit,
    onSelectBuiltInPreset: (String) -> Unit,
    onSelectUserPreset: (String) -> Unit,
    onResetAll: () -> Unit,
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
    Column(
        modifier = modifier
            .fillMaxWidth()
            .obsidianGlassChrome(
                shape = RoundedCornerShape(24.dp),
                containerColor = DockGlassBg,
                borderColor = DockGlassBorder,
                grainAlpha = 0.018f,
                specularHighlight = true,
                chromeAlpha = chromeAlpha,
            )
            // Absorb non-control taps on dock background so HUD does not accidentally hide.
            .pointerInput(Unit) { detectTapGestures { } }
            .padding(top = 8.dp, bottom = 10.dp)
            .testTag("studio_bottom_dock"),
    ) {
        // Row 1: Contextual Single-Control Stage (stays at 1.0f alpha during float slider drag).
        ActiveControlStage(
            selectedItem = selectedItem,
            manifest = manifest,
            state = state,
            chromeAlpha = chromeAlpha,
            onSliderDragStateChanged = onSliderDragStateChanged,
            onSelectBuiltInPreset = onSelectBuiltInPreset,
            onSelectUserPreset = onSelectUserPreset,
            onResetAll = onResetAll,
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

        HorizontalDivider(
            thickness = 1.dp,
            color = DockInnerDivider,
            modifier = Modifier
                .padding(top = 4.dp, bottom = 6.dp)
                .graphicsLayer { alpha = chromeAlpha() },
        )

        // Row 2: Snappy horizontal scrollable Parameter Wheel / Chip Strip.
        ParameterWheelStrip(
            items = controlItems,
            selectedId = selectedItem.id,
            manifest = manifest,
            state = state,
            onSelect = onSelectControl,
            modifier = Modifier.graphicsLayer { alpha = chromeAlpha() },
        )

        HorizontalDivider(
            thickness = 1.dp,
            color = DockInnerDivider,
            modifier = Modifier
                .padding(top = 8.dp, bottom = 8.dp)
                .graphicsLayer { alpha = chromeAlpha() },
        )

        // Row 3: Compact Action Footer (Reset all + Save preset + Set as wallpaper).
        StudioDockFooter(
            isApplyingWallpaper = state.isApplyingWallpaper,
            onResetAll = onResetAll,
            onSavePreset = onOpenSavePreset,
            onSetAsWallpaper = onSetAsWallpaper,
            modifier = Modifier.graphicsLayer { alpha = chromeAlpha() },
        )
    }
}

@Composable
private fun StudioDockFooter(
    isApplyingWallpaper: Boolean,
    onResetAll: () -> Unit,
    onSavePreset: () -> Unit,
    onSetAsWallpaper: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val actionShape = RoundedCornerShape(12.dp)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Compact Reset all icon button
        Box(
            modifier = Modifier
                .size(42.dp)
                .clip(actionShape)
                .background(FooterSecondaryBg, actionShape)
                .border(1.dp, TopPillBorder, actionShape)
                .clickable(role = Role.Button, onClick = onResetAll)
                .testTag("studio_reset_all")
                .semantics { contentDescription = "Reset all" },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = VitroIcons.Reset,
                contentDescription = null,
                tint = ObsidianTokens.TextPrimary,
                modifier = Modifier.size(18.dp),
            )
        }

        // Save preset button
        OutlinedButton(
            onClick = onSavePreset,
            shape = actionShape,
            colors = ButtonDefaults.outlinedButtonColors(
                containerColor = FooterSecondaryBg,
                contentColor = ObsidianTokens.TextPrimary,
            ),
            border = BorderStroke(1.dp, TopPillBorder),
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
            modifier = Modifier
                .weight(1f)
                .height(42.dp)
                .testTag("studio_save_preset"),
        ) {
            Text(
                text = "Save preset",
                style = MaterialTheme.typography.labelLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        // Primary Set as wallpaper button
        Button(
            onClick = onSetAsWallpaper,
            enabled = !isApplyingWallpaper,
            shape = actionShape,
            colors = ButtonDefaults.buttonColors(
                containerColor = ObsidianTokens.PrimaryCta,
                contentColor = ObsidianTokens.OnPrimaryCta,
                disabledContainerColor = ObsidianTokens.SurfaceElevated,
                disabledContentColor = ObsidianTokens.TextMuted,
            ),
            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 0.dp),
            modifier = Modifier
                .weight(1.3f)
                .height(42.dp)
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
private fun StatusBannerPill(
    banner: StudioStatusBanner,
    onDismiss: () -> Unit,
) {
    val shape = RoundedCornerShape(12.dp)
    val borderColor = if (banner.isError) ObsidianTokens.Error else TopPillSelectedBorder
    val textColor = if (banner.isError) ObsidianTokens.ErrorText else ObsidianTokens.TextPrimary
    Row(
        modifier = Modifier
            .clip(shape)
            .background(TopPillBg, shape)
            .border(1.dp, borderColor, shape)
            .clickable(role = Role.Button, onClick = onDismiss)
            .heightIn(min = 42.dp)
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
private fun LoadingOverlay(modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .obsidianGlass(
                shape = RoundedCornerShape(14.dp),
                containerColor = TopPillBg,
                borderColor = TopPillBorder,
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
                containerColor = DockGlassBg,
                borderColor = TopPillSelectedBorder,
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

private val TopPillBg = Color(0x880B0D12)
private val TopPillBorder = Color(0x24FFFFFF) // 14% white
private val TopPillSelectedBg = Color(0xBF222633)
private val TopPillSelectedBorder = Color(0x4DFFFFFF) // 30% white
private val TopIconRestingTint = Color(0xFFD4D7E0)

private val DockGlassBg = Color(0x920B0D12)
private val DockGlassBorder = Color(0x24FFFFFF) // 14% white
private val DockInnerDivider = Color(0x17FFFFFF) // 9% white
private val FooterSecondaryBg = Color(0x66191C26)

private const val SLIDER_GHOST_ALPHA: Float = 0.12f
private const val SLIDER_GHOST_ANIM_MS: Int = 180
private const val HUD_SHOW_ANIM_MS: Int = 200
private const val HUD_HIDE_ANIM_MS: Int = 180
private const val STATUS_BANNER_AUTO_DISMISS_MS: Long = 2_800L
