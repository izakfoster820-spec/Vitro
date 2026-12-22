package com.izakfoster.vitro.ui.library

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.izakfoster.vitro.BuildConfig
import com.izakfoster.vitro.R
import com.izakfoster.vitro.core.VitroActions
import com.izakfoster.vitro.core.VitroPaths
import com.izakfoster.vitro.data.WallpaperState
import com.izakfoster.vitro.data.WallpaperStatus
import com.izakfoster.vitro.pkg.PackageStore
import com.izakfoster.vitro.pkg.model.InstalledPackage
import com.izakfoster.vitro.ui.common.DeleteConfirmDialog
import com.izakfoster.vitro.ui.common.ImportErrorDialog
import com.izakfoster.vitro.ui.common.ImportSummarySheet
import com.izakfoster.vitro.ui.common.ReplaceConfirmDialog
import com.izakfoster.vitro.ui.common.ThumbnailCache
import com.izakfoster.vitro.ui.common.WallpaperStatusDialog
import com.izakfoster.vitro.ui.theme.ObsidianMonoStyle
import com.izakfoster.vitro.ui.theme.ObsidianTabularLabelStyle
import com.izakfoster.vitro.ui.theme.ObsidianTokens
import com.izakfoster.vitro.ui.theme.VitroIcons
import com.izakfoster.vitro.ui.theme.obsidianGlass
import com.izakfoster.vitro.ui.theme.obsidianPill
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun LibraryScreen(
    viewModel: LibraryViewModel,
    packageStore: PackageStore,
    paths: VitroPaths,
    thumbnailCache: ThumbnailCache,
    gridColumns: Int,
    horizontalPadding: Dp,
    onOpenStudio: (packageId: String, presetId: String?) -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }

    var pendingExportPackage by remember { mutableStateOf<InstalledPackage?>(null) }

    val importPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris: List<Uri> ->
        if (uris.isNotEmpty()) {
            scope.launch {
                val staged = ImportStager.stageUris(
                    contentResolver = context.contentResolver,
                    uris = uris,
                    paths = paths,
                )
                viewModel.enqueueStagedImports(staged)
            }
        }
    }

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

    val startExport: (InstalledPackage) -> Unit = { pkg ->
        pendingExportPackage = pkg
        exportLauncher.launch("${pkg.id}.vtr")
    }

    // Refresh wallpaper status on Activity resume.
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                viewModel.refreshAll()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // Stay fresh when `:wallpaper` emits ACTION_STATUS_UPDATED.
    DisposableEffect(context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                if (intent?.action == VitroActions.ACTION_STATUS_UPDATED) {
                    viewModel.refreshStatus()
                }
            }
        }
        val filter = IntentFilter(VitroActions.ACTION_STATUS_UPDATED)
        ContextCompat.registerReceiver(
            context,
            receiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        onDispose {
            try {
                context.unregisterReceiver(receiver)
            } catch (_: Throwable) {
                // Already unregistered.
            }
        }
    }

    LaunchedEffect(state.snackbarMessage) {
        val msg = state.snackbarMessage ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(msg)
        viewModel.clearSnackbar()
    }

    val isCompletelyEmpty = state.packages.isEmpty() && state.presets.isEmpty()
    val launchImport = { importPicker.launch(arrayOf("*/*")) }

    Scaffold(
        modifier = modifier
            .fillMaxSize()
            .background(ObsidianTokens.Canvas),
        containerColor = ObsidianTokens.Canvas,
        contentWindowInsets = WindowInsets.safeDrawing,
        snackbarHost = { SnackbarHost(snackbarHostState) },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            LibraryTopBar(
                horizontalPadding = horizontalPadding,
                showCompactImport = !isCompletelyEmpty,
                isImporting = state.isImporting,
                onImportClick = launchImport,
                onSettingsClick = onOpenSettings,
            )

            val progress = state.importProgress
            if (state.isImporting && progress != null) {
                ImportProgressBar(
                    progress = progress,
                    horizontalPadding = horizontalPadding,
                )
            }

            val bannerStatus = state.wallpaperStatus
            if (state.showStatusBanner && bannerStatus != null) {
                val pkgName = state.packages.firstOrNull { it.id == bannerStatus.packageId }?.manifest?.name
                WallpaperStatusBanner(
                    status = bannerStatus,
                    packageName = pkgName,
                    horizontalPadding = horizontalPadding,
                    onClick = { viewModel.openStatusDetails() },
                )
            }

            if (isCompletelyEmpty) {
                EmptyLibraryContent(
                    isImporting = state.isImporting,
                    horizontalPadding = horizontalPadding,
                    onImportClick = launchImport,
                    modifier = Modifier.weight(1f),
                )
            } else {
                LibraryTabs(
                    selectedTab = state.selectedTab,
                    packageCount = state.packages.size,
                    presetCount = state.presets.size,
                    horizontalPadding = horizontalPadding,
                    onSelectTab = viewModel::selectTab,
                )

                when (state.selectedTab) {
                    LibraryTab.PACKAGES -> {
                        if (state.packages.isEmpty()) {
                            EmptyLibraryContent(
                                isImporting = state.isImporting,
                                horizontalPadding = horizontalPadding,
                                onImportClick = launchImport,
                                modifier = Modifier.weight(1f),
                            )
                        } else {
                            PackagesGrid(
                                packages = state.packages,
                                activePackageId = state.activePackageId,
                                thumbnailCache = thumbnailCache,
                                columns = gridColumns,
                                horizontalPadding = horizontalPadding,
                                onOpenPackage = { pkg -> onOpenStudio(pkg.id, null) },
                                onExportPackage = startExport,
                                onDeletePackage = viewModel::requestDeletePackage,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                    LibraryTab.PRESETS -> {
                        SavedPresetsList(
                            presets = state.presets,
                            horizontalPadding = horizontalPadding,
                            onOpenPreset = { item ->
                                if (!item.isOrphaned) {
                                    onOpenStudio(item.preset.packageId, item.preset.id)
                                }
                            },
                            onDeletePreset = { item -> viewModel.deletePreset(item.preset.id) },
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }
    }

    state.pendingReplace?.let { pending ->
        ReplaceConfirmDialog(
            existing = pending.existing,
            incoming = pending.incoming,
            isActiveWallpaper = pending.isActiveWallpaper,
            onConfirm = viewModel::confirmReplace,
            onCancel = viewModel::cancelReplace,
        )
    }

    state.importSummary?.let { summary ->
        ImportSummarySheet(
            entries = summary,
            onSelectError = { error -> viewModel.openErrorDialog(error) },
            onDismiss = viewModel::dismissImportSummary,
        )
    }

    state.activeErrorDialog?.let { error ->
        ImportErrorDialog(
            error = error,
            glRenderer = state.glRenderer,
            appVersion = BuildConfig.VERSION_NAME,
            onDismiss = viewModel::dismissErrorDialog,
        )
    }

    state.pendingDeletePackage?.let { pkg ->
        DeleteConfirmDialog(
            pkg = pkg,
            isActiveWallpaper = state.activePackageId == pkg.id,
            onConfirm = viewModel::confirmDeletePackage,
            onDismiss = viewModel::dismissDeletePackage,
        )
    }

    if (state.showStatusDetails) {
        state.wallpaperStatus?.let { status ->
            val pkgName = state.packages.firstOrNull { it.id == status.packageId }?.manifest?.name
            WallpaperStatusDialog(
                status = status,
                packageName = pkgName,
                onDismiss = viewModel::dismissStatusDetails,
            )
        }
    }
}

@Composable
private fun LibraryTopBar(
    horizontalPadding: Dp,
    showCompactImport: Boolean,
    isImporting: Boolean,
    onImportClick: () -> Unit,
    onSettingsClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = horizontalPadding, end = (horizontalPadding - 4.dp).coerceAtLeast(12.dp))
            .padding(top = 12.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = stringResource(R.string.library_title),
            style = MaterialTheme.typography.headlineMedium,
            color = ObsidianTokens.TextPrimary,
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )

        if (showCompactImport) {
            Button(
                onClick = onImportClick,
                enabled = !isImporting,
                modifier = Modifier.heightIn(min = 48.dp),
                shape = RoundedCornerShape(10.dp),
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = ObsidianTokens.PrimaryCta,
                    contentColor = ObsidianTokens.OnPrimaryCta,
                    disabledContainerColor = ObsidianTokens.SurfaceElevated,
                    disabledContentColor = ObsidianTokens.TextMuted,
                ),
            ) {
                Icon(
                    imageVector = VitroIcons.Add,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(text = "Import", style = MaterialTheme.typography.labelLarge)
            }
            Spacer(modifier = Modifier.width(6.dp))
        }

        IconButton(
            onClick = onSettingsClick,
            modifier = Modifier.size(48.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .obsidianGlass(
                        shape = RoundedCornerShape(10.dp),
                        containerColor = ObsidianTokens.SurfaceElevated,
                        borderColor = ObsidianTokens.HairlineControl,
                        grainAlpha = 0.02f,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = VitroIcons.Settings,
                    contentDescription = stringResource(R.string.settings_title),
                    tint = ObsidianTokens.TextPrimary,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
    }
}

@Composable
private fun ImportProgressBar(
    progress: ImportProgress,
    horizontalPadding: Dp,
) {
    val fraction = if (progress.total > 0) {
        (progress.current.toFloat() / progress.total.toFloat()).coerceIn(0f, 1f)
    } else {
        0f
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = horizontalPadding, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            text = "Importing ${progress.current} of ${progress.total}: ${progress.currentLabel}",
            style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
            color = ObsidianTokens.TextSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        LinearProgressIndicator(
            progress = { fraction },
            modifier = Modifier.fillMaxWidth(),
            color = ObsidianTokens.SliderTrackActive,
            trackColor = ObsidianTokens.SurfaceElevated,
        )
    }
}

@Composable
private fun WallpaperStatusBanner(
    status: WallpaperStatus,
    packageName: String?,
    horizontalPadding: Dp,
    onClick: () -> Unit,
) {
    val isError = status.state == WallpaperState.ERROR || status.state == WallpaperState.FAILED
    val borderColor = if (isError) ObsidianTokens.Error else ObsidianTokens.HairlineBorderStrong
    val iconTint = if (isError) ObsidianTokens.ErrorText else ObsidianTokens.WarningText
    val labelPrefix = packageName ?: status.packageId ?: "Live wallpaper"
    val summary = when {
        !status.message.isNullOrBlank() -> "$labelPrefix: ${status.message}"
        status.state == WallpaperState.SAFE_MODE -> "$labelPrefix is running in safe mode."
        else -> "$labelPrefix failed to load on this device."
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = horizontalPadding, vertical = 6.dp)
            .obsidianGlass(
                shape = RoundedCornerShape(14.dp),
                containerColor = if (isError) ObsidianTokens.ErrorContainer else ObsidianTokens.Surface,
                borderColor = borderColor,
            )
            .clickable(onClick = onClick)
            .heightIn(min = 48.dp)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(
            imageVector = if (isError) VitroIcons.Error else VitroIcons.Info,
            contentDescription = null,
            tint = iconTint,
            modifier = Modifier.size(18.dp),
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = summary,
                style = MaterialTheme.typography.bodySmall,
                color = ObsidianTokens.TextPrimary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = "Tap for details",
                style = MaterialTheme.typography.labelMedium,
                color = ObsidianTokens.TextSecondary,
            )
        }
    }
}

@Composable
private fun EmptyLibraryContent(
    isImporting: Boolean,
    horizontalPadding: Dp,
    onImportClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = horizontalPadding),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier.widthIn(max = 360.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(
                modifier = Modifier
                    .size(56.dp)
                    .obsidianGlass(
                        shape = RoundedCornerShape(16.dp),
                        containerColor = ObsidianTokens.Surface,
                        borderColor = ObsidianTokens.HairlineControl,
                        grainAlpha = 0.028f,
                        specularHighlight = true,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = VitroIcons.ShaderMark,
                    contentDescription = null,
                    tint = ObsidianTokens.TextPrimary,
                    modifier = Modifier.size(26.dp),
                )
            }
            Spacer(modifier = Modifier.height(20.dp))
            Text(
                text = "No shader packages yet.",
                style = MaterialTheme.typography.headlineSmall,
                color = ObsidianTokens.TextPrimary,
                textAlign = TextAlign.Center,
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = stringResource(R.string.library_empty_message),
                style = MaterialTheme.typography.bodyMedium,
                color = ObsidianTokens.TextSecondary,
                textAlign = TextAlign.Center,
            )
            Spacer(modifier = Modifier.height(24.dp))
            Button(
                onClick = onImportClick,
                enabled = !isImporting,
                modifier = Modifier.heightIn(min = 48.dp),
                shape = RoundedCornerShape(10.dp),
                contentPadding = PaddingValues(horizontal = 24.dp, vertical = 12.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = ObsidianTokens.PrimaryCta,
                    contentColor = ObsidianTokens.OnPrimaryCta,
                    disabledContainerColor = ObsidianTokens.SurfaceElevated,
                    disabledContentColor = ObsidianTokens.TextMuted,
                ),
            ) {
                Icon(
                    imageVector = VitroIcons.Add,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(text = "Import", style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}

@Composable
private fun LibraryTabs(
    selectedTab: LibraryTab,
    packageCount: Int,
    presetCount: Int,
    horizontalPadding: Dp,
    onSelectTab: (LibraryTab) -> Unit,
) {
    val trackShape = RoundedCornerShape(12.dp)
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = horizontalPadding, vertical = 6.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        Row(
            modifier = Modifier
                .widthIn(max = 420.dp)
                .fillMaxWidth()
                .clip(trackShape)
                .background(ObsidianTokens.ControlTrack, trackShape)
                .border(1.dp, ObsidianTokens.HairlineSubtle, trackShape)
                .padding(3.dp)
                .selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            SegmentedTabPill(
                label = "Packages ($packageCount)",
                selected = selectedTab == LibraryTab.PACKAGES,
                onClick = { onSelectTab(LibraryTab.PACKAGES) },
                modifier = Modifier.weight(1f),
            )
            SegmentedTabPill(
                label = "Saved presets ($presetCount)",
                selected = selectedTab == LibraryTab.PRESETS,
                onClick = { onSelectTab(LibraryTab.PRESETS) },
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun SegmentedTabPill(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .heightIn(min = 48.dp)
            .obsidianPill(
                selected = selected,
                shape = RoundedCornerShape(9.dp),
            )
            .selectable(
                selected = selected,
                role = Role.Tab,
                onClick = onClick,
            )
            .padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = ObsidianTabularLabelStyle,
            color = if (selected) ObsidianTokens.TextPrimary else ObsidianTokens.TextSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun PackagesGrid(
    packages: List<InstalledPackage>,
    activePackageId: String?,
    thumbnailCache: ThumbnailCache,
    columns: Int,
    horizontalPadding: Dp,
    onOpenPackage: (InstalledPackage) -> Unit,
    onExportPackage: (InstalledPackage) -> Unit,
    onDeletePackage: (InstalledPackage) -> Unit,
    modifier: Modifier = Modifier,
) {
    LazyVerticalGrid(
        columns = GridCells.Fixed(columns),
        modifier = modifier.fillMaxWidth(),
        contentPadding = PaddingValues(
            start = horizontalPadding,
            end = horizontalPadding,
            top = 12.dp,
            bottom = 24.dp,
        ),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        items(items = packages, key = { it.id }) { pkg ->
            PackageTile(
                pkg = pkg,
                isActive = activePackageId == pkg.id,
                thumbnailCache = thumbnailCache,
                onClick = { onOpenPackage(pkg) },
                onExport = { onExportPackage(pkg) },
                onDelete = { onDeletePackage(pkg) },
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PackageTile(
    pkg: InstalledPackage,
    isActive: Boolean,
    thumbnailCache: ThumbnailCache,
    onClick: () -> Unit,
    onExport: () -> Unit,
    onDelete: () -> Unit,
) {
    var menuExpanded by remember { mutableStateOf(false) }
    val previewFile = pkg.previewFile
    val fileKey = remember(
        pkg.id,
        previewFile?.absolutePath,
        previewFile?.lastModified(),
        previewFile?.length(),
    ) {
        if (previewFile == null) {
            null
        } else {
            "${previewFile.absolutePath}:${previewFile.lastModified()}:${previewFile.length()}"
        }
    }

    // Synchronous cache lookup ensures cached previews paint on frame 0 with zero flicker.
    var thumbnail by remember(fileKey) {
        mutableStateOf(thumbnailCache.getCached(previewFile))
    }

    LaunchedEffect(fileKey) {
        if (thumbnail == null && previewFile != null) {
            thumbnail = thumbnailCache.load(previewFile)
        }
    }

    val tileShape = RoundedCornerShape(16.dp)
    val scrimBrush = remember {
        Brush.verticalGradient(
            0.0f to Color.Transparent,
            0.42f to Color(0x9E09090B),
            1.0f to Color(0xF009090B),
        )
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(3f / 4f)
            .clip(tileShape)
            .background(ObsidianTokens.Surface, tileShape)
            .border(
                width = 1.dp,
                color = if (isActive) ObsidianTokens.HairlineBorderStrong else ObsidianTokens.HairlineControl,
                shape = tileShape,
            )
            .combinedClickable(
                onClick = onClick,
                onLongClick = { menuExpanded = true },
            ),
    ) {
        val bmp = thumbnail
        if (bmp != null) {
            Image(
                bitmap = bmp,
                contentDescription = pkg.manifest.name,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(ObsidianTokens.Surface),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = VitroIcons.ShaderMark,
                    contentDescription = null,
                    tint = ObsidianTokens.TextMuted,
                    modifier = Modifier.size(28.dp),
                )
            }
        }

        // Monochrome black-to-transparent bottom readability scrim strictly over artwork.
        Box(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .fillMaxHeight(0.50f)
                .background(scrimBrush),
        )

        if (isActive) {
            Row(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(10.dp)
                    .obsidianGlass(
                        shape = RoundedCornerShape(999.dp),
                        containerColor = ObsidianTokens.GlassScrim,
                        borderColor = ObsidianTokens.HairlineBorderStrong,
                        grainAlpha = 0f,
                    )
                    .padding(horizontal = 9.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(ObsidianTokens.PrimaryCta),
                )
                Text(
                    text = "Active",
                    style = MaterialTheme.typography.labelMedium,
                    color = ObsidianTokens.TextPrimary,
                )
            }
        }

        Row(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .fillMaxWidth()
                .padding(start = 12.dp, bottom = 6.dp, end = 2.dp),
            verticalAlignment = Alignment.Bottom,
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(bottom = 6.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = pkg.manifest.name,
                    style = MaterialTheme.typography.titleSmall,
                    color = ObsidianTokens.TextPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val author = pkg.manifest.author?.takeIf { it.isNotBlank() }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (author != null) {
                        Text(
                            text = author,
                            style = MaterialTheme.typography.bodySmall,
                            color = ObsidianTokens.TextSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                    }
                    Text(
                        text = "v${pkg.manifest.version}",
                        style = ObsidianMonoStyle,
                        color = ObsidianTokens.TextSecondary,
                        maxLines = 1,
                    )
                }
            }

            Box {
                IconButton(
                    onClick = { menuExpanded = true },
                    modifier = Modifier.size(48.dp),
                ) {
                    Icon(
                        imageVector = VitroIcons.MoreVert,
                        contentDescription = "Actions for ${pkg.manifest.name}",
                        tint = ObsidianTokens.TextPrimary,
                    )
                }
                DropdownMenu(
                    expanded = menuExpanded,
                    onDismissRequest = { menuExpanded = false },
                    containerColor = ObsidianTokens.SurfaceElevated,
                    border = BorderStroke(1.dp, ObsidianTokens.HairlineControl),
                    shape = RoundedCornerShape(12.dp),
                ) {
                    DropdownMenuItem(
                        text = {
                            Text(
                                text = "Export .vtr",
                                style = MaterialTheme.typography.bodyMedium,
                                color = ObsidianTokens.TextPrimary,
                            )
                        },
                        leadingIcon = {
                            Icon(
                                imageVector = VitroIcons.Export,
                                contentDescription = null,
                                tint = ObsidianTokens.TextPrimary,
                                modifier = Modifier.size(18.dp),
                            )
                        },
                        onClick = {
                            menuExpanded = false
                            onExport()
                        },
                    )
                    DropdownMenuItem(
                        text = {
                            Text(
                                text = "Delete",
                                style = MaterialTheme.typography.bodyMedium,
                                color = ObsidianTokens.ErrorText,
                            )
                        },
                        leadingIcon = {
                            Icon(
                                imageVector = VitroIcons.Delete,
                                contentDescription = null,
                                tint = ObsidianTokens.ErrorText,
                                modifier = Modifier.size(18.dp),
                            )
                        },
                        onClick = {
                            menuExpanded = false
                            onDelete()
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun SavedPresetsList(
    presets: List<SavedPresetItem>,
    horizontalPadding: Dp,
    onOpenPreset: (SavedPresetItem) -> Unit,
    onDeletePreset: (SavedPresetItem) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (presets.isEmpty()) {
        Box(
            modifier = modifier
                .fillMaxWidth()
                .padding(horizontal = horizontalPadding),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = "No saved presets yet.",
                style = MaterialTheme.typography.bodyMedium,
                color = ObsidianTokens.TextSecondary,
            )
        }
        return
    }

    LazyColumn(
        modifier = modifier.fillMaxWidth(),
        contentPadding = PaddingValues(horizontal = horizontalPadding, vertical = 12.dp),
    ) {
        item(key = "presets_group") {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .obsidianGlass(
                        shape = RoundedCornerShape(14.dp),
                        containerColor = ObsidianTokens.Surface,
                        borderColor = ObsidianTokens.HairlineSubtle,
                        grainAlpha = 0.024f,
                    ),
            ) {
                presets.forEachIndexed { index, item ->
                    if (index > 0) {
                        HorizontalDivider(
                            color = ObsidianTokens.HairlineSubtle,
                            modifier = Modifier.padding(horizontal = 14.dp),
                        )
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .then(
                                if (!item.isOrphaned) {
                                    Modifier.clickable { onOpenPreset(item) }
                                } else {
                                    Modifier
                                },
                            )
                            .heightIn(min = 60.dp)
                            .padding(start = 14.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    text = item.preset.name,
                                    style = MaterialTheme.typography.titleSmall,
                                    color = ObsidianTokens.TextPrimary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false),
                                )
                                if (item.isOrphaned) {
                                    Text(
                                        text = "Orphaned",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = ObsidianTokens.WarningText,
                                    )
                                }
                            }
                            Text(
                                text = item.packageName ?: "Missing package (${item.preset.packageId})",
                                style = MaterialTheme.typography.bodySmall,
                                color = ObsidianTokens.TextSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }

                        TextButton(
                            onClick = { onDeletePreset(item) },
                            modifier = Modifier.heightIn(min = 48.dp),
                            colors = ButtonDefaults.textButtonColors(
                                contentColor = ObsidianTokens.ErrorText,
                            ),
                        ) {
                            Text(text = "Delete", style = MaterialTheme.typography.labelLarge)
                        }
                    }
                }
            }
        }
    }
}
