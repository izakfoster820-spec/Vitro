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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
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
import androidx.compose.material3.Surface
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
import androidx.compose.ui.graphics.ImageBitmap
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
import com.izakfoster.vitro.ui.theme.ObsidianTokens
import com.izakfoster.vitro.ui.theme.VitroIcons
import com.izakfoster.vitro.ui.theme.obsidianGlass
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
        modifier = modifier.fillMaxSize(),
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
            .padding(start = horizontalPadding, end = (horizontalPadding - 8.dp).coerceAtLeast(8.dp))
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
                    containerColor = ObsidianTokens.TextPrimary,
                    contentColor = ObsidianTokens.Canvas,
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
            Spacer(modifier = Modifier.width(4.dp))
        }

        IconButton(
            onClick = onSettingsClick,
            modifier = Modifier.size(48.dp),
        ) {
            Icon(
                imageVector = VitroIcons.Settings,
                contentDescription = stringResource(R.string.settings_title),
                tint = ObsidianTokens.TextPrimary,
            )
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
            style = MaterialTheme.typography.bodySmall,
            color = ObsidianTokens.TextSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        LinearProgressIndicator(
            progress = { fraction },
            modifier = Modifier.fillMaxWidth(),
            color = ObsidianTokens.TextPrimary,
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
                containerColor = if (isError) ObsidianTokens.ErrorContainer else ObsidianTokens.GlassTint,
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
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = horizontalPadding),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(
            imageVector = VitroIcons.ShaderMark,
            contentDescription = null,
            tint = ObsidianTokens.TextSecondary,
            modifier = Modifier.size(36.dp),
        )
        Spacer(modifier = Modifier.height(16.dp))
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
            modifier = Modifier.padding(horizontal = 12.dp),
        )
        Spacer(modifier = Modifier.height(24.dp))
        Button(
            onClick = onImportClick,
            enabled = !isImporting,
            modifier = Modifier.heightIn(min = 48.dp),
            shape = RoundedCornerShape(10.dp),
            contentPadding = PaddingValues(horizontal = 24.dp, vertical = 12.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = ObsidianTokens.TextPrimary,
                contentColor = ObsidianTokens.Canvas,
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

@Composable
private fun LibraryTabs(
    selectedTab: LibraryTab,
    packageCount: Int,
    presetCount: Int,
    horizontalPadding: Dp,
    onSelectTab: (LibraryTab) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = horizontalPadding, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        TabItem(
            label = "Packages ($packageCount)",
            selected = selectedTab == LibraryTab.PACKAGES,
            onClick = { onSelectTab(LibraryTab.PACKAGES) },
        )
        TabItem(
            label = "Saved presets ($presetCount)",
            selected = selectedTab == LibraryTab.PRESETS,
            onClick = { onSelectTab(LibraryTab.PRESETS) },
        )
    }
    HorizontalDivider(
        modifier = Modifier.padding(horizontal = horizontalPadding),
        color = ObsidianTokens.HairlineBorder,
    )
}

@Composable
private fun TabItem(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Column(
        modifier = Modifier
            .clickable(role = Role.Tab, onClick = onClick)
            .heightIn(min = 48.dp),
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Spacer(modifier = Modifier.height(2.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.titleSmall,
            color = if (selected) ObsidianTokens.TextPrimary else ObsidianTokens.TextSecondary,
        )
        Box(
            modifier = Modifier
                .width(if (selected) 36.dp else 0.dp)
                .height(2.dp)
                .background(if (selected) ObsidianTokens.TextPrimary else ObsidianTokens.Canvas),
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
            top = 16.dp,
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
    var thumbnail by remember(pkg.previewFile?.absolutePath, pkg.previewFile?.lastModified(), pkg.previewFile?.length()) {
        mutableStateOf<ImageBitmap?>(null)
    }

    LaunchedEffect(pkg.previewFile?.absolutePath, pkg.previewFile?.lastModified(), pkg.previewFile?.length()) {
        val file = pkg.previewFile
        thumbnail = if (file != null) thumbnailCache.load(file) else null
    }

    val tileShape = RoundedCornerShape(14.dp)
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .obsidianGlass(
                shape = tileShape,
                containerColor = ObsidianTokens.GlassTint,
                borderColor = if (isActive) ObsidianTokens.HairlineBorderStrong else ObsidianTokens.HairlineBorder,
            )
            .combinedClickable(
                onClick = onClick,
                onLongClick = { menuExpanded = true },
            ),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(9f / 12f)
                    .background(ObsidianTokens.Canvas),
                contentAlignment = Alignment.Center,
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
                    Icon(
                        imageVector = VitroIcons.ShaderMark,
                        contentDescription = null,
                        tint = ObsidianTokens.TextMuted,
                        modifier = Modifier.size(28.dp),
                    )
                }

                if (isActive) {
                    Surface(
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .padding(8.dp),
                        shape = RoundedCornerShape(6.dp),
                        color = ObsidianTokens.GlassScrim,
                        border = BorderStroke(1.dp, ObsidianTokens.HairlineBorderStrong),
                    ) {
                        Text(
                            text = "Active",
                            style = MaterialTheme.typography.labelMedium,
                            color = ObsidianTokens.TextPrimary,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                        )
                    }
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(ObsidianTokens.GlassScrim)
                    .padding(start = 12.dp, top = 8.dp, bottom = 8.dp, end = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = pkg.manifest.name,
                        style = MaterialTheme.typography.titleSmall,
                        color = ObsidianTokens.TextPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = pkg.manifest.author?.takeIf { it.isNotBlank() } ?: "v${pkg.manifest.version}",
                        style = MaterialTheme.typography.bodySmall,
                        color = ObsidianTokens.TextSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                Box {
                    IconButton(
                        onClick = { menuExpanded = true },
                        modifier = Modifier.size(48.dp),
                    ) {
                        Icon(
                            imageVector = VitroIcons.MoreVert,
                            contentDescription = "Actions for ${pkg.manifest.name}",
                            tint = ObsidianTokens.TextSecondary,
                        )
                    }
                    DropdownMenu(
                        expanded = menuExpanded,
                        onDismissRequest = { menuExpanded = false },
                        containerColor = ObsidianTokens.SurfaceElevated,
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
        items(items = presets, key = { it.preset.id }) { item ->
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
                    .padding(vertical = 10.dp),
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
            HorizontalDivider(color = ObsidianTokens.HairlineBorder)
        }
    }
}
