package com.izakfoster.vitro.ui.nav

import androidx.compose.animation.ContentTransform
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.adaptive.currentWindowAdaptiveInfo
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberNavBackStack
import androidx.navigation3.ui.NavDisplay
import androidx.window.core.layout.WindowSizeClass
import com.izakfoster.vitro.AppGraph
import com.izakfoster.vitro.ui.library.LibraryScreen
import com.izakfoster.vitro.ui.library.LibraryViewModel
import com.izakfoster.vitro.ui.library.StagedImportItem
import com.izakfoster.vitro.ui.settings.SettingsScreen
import com.izakfoster.vitro.ui.settings.SettingsViewModel
import com.izakfoster.vitro.ui.studio.StudioScreen
import com.izakfoster.vitro.ui.studio.StudioViewModel
import com.izakfoster.vitro.ui.theme.ObsidianTokens
import kotlinx.coroutines.flow.Flow

@Composable
fun VitroNavHost(
    appGraph: AppGraph,
    incomingStagedImports: Flow<List<StagedImportItem>>,
    modifier: Modifier = Modifier,
) {
    val backStack = rememberNavBackStack(
        configuration = VitroNavSavedStateConfiguration,
        VitroDestination.Library,
    )
    val entryStoreHolder: NavEntryViewModelStoreHolder = viewModel()

    val windowSizeClass = currentWindowAdaptiveInfo().windowSizeClass
    val gridColumns = when {
        windowSizeClass.isWidthAtLeastBreakpoint(WindowSizeClass.WIDTH_DP_EXPANDED_LOWER_BOUND) -> 4
        windowSizeClass.isWidthAtLeastBreakpoint(WindowSizeClass.WIDTH_DP_MEDIUM_LOWER_BOUND) -> 3
        else -> 2
    }
    val horizontalPadding = when {
        windowSizeClass.isWidthAtLeastBreakpoint(WindowSizeClass.WIDTH_DP_EXPANDED_LOWER_BOUND) -> 32.dp
        windowSizeClass.isWidthAtLeastBreakpoint(WindowSizeClass.WIDTH_DP_MEDIUM_LOWER_BOUND) -> 24.dp
        else -> 16.dp
    }

    val libraryViewModel: LibraryViewModel = viewModel(
        factory = remember(appGraph) {
            LibraryViewModel.factory(
                packageStore = appGraph.packageStore,
                packageImporter = appGraph.packageImporter,
                presetStore = appGraph.presetStore,
                activeConfigStore = appGraph.activeConfigStore,
                wallpaperStatusStore = appGraph.wallpaperStatusStore,
                glRendererProvider = { appGraph.glValidator.lastGlRenderer },
                onPackageMutated = { pkgId -> appGraph.thumbnailCache.evictForPackage(pkgId) },
            )
        },
    )

    val settingsViewModel: SettingsViewModel = viewModel(
        factory = remember(appGraph) {
            SettingsViewModel.factory(
                settingsStore = appGraph.settingsStore,
                packageStore = appGraph.packageStore,
                activeConfigStore = appGraph.activeConfigStore,
                wallpaperStatusStore = appGraph.wallpaperStatusStore,
                powerGovernor = appGraph.powerGovernor,
                glRendererProvider = { appGraph.glValidator.lastGlRenderer },
                onPackageMutated = { pkgId -> appGraph.thumbnailCache.evictForPackage(pkgId) },
            )
        },
    )

    val currentTop = backStack.lastOrNull()
    var previousTop by remember { mutableStateOf<NavKey?>(currentTop) }
    LaunchedEffect(currentTop) {
        if (currentTop == VitroDestination.Library && previousTop is VitroDestination.Studio) {
            libraryViewModel.refreshAll()
        }
        previousTop = currentTop
    }

    LaunchedEffect(incomingStagedImports, libraryViewModel) {
        incomingStagedImports.collect { batch ->
            if (batch.isNotEmpty()) {
                while (backStack.size > 1) {
                    backStack.removeLastOrNull()
                }
                libraryViewModel.enqueueStagedImports(batch)
            }
        }
    }

    NavDisplay(
        backStack = backStack,
        modifier = modifier
            .fillMaxSize()
            .background(ObsidianTokens.Canvas),
        onBack = {
            if (backStack.size > 1) {
                backStack.removeLastOrNull()
            }
        },
        transitionSpec = {
            ContentTransform(
                targetContentEnter = slideInHorizontally(
                    animationSpec = tween(durationMillis = 190, easing = FastOutSlowInEasing),
                ) { fullWidth -> fullWidth },
                initialContentExit = slideOutHorizontally(
                    animationSpec = tween(durationMillis = 190, easing = FastOutSlowInEasing),
                ) { fullWidth -> -fullWidth / 4 },
                targetContentZIndex = 2f,
                sizeTransform = SizeTransform(clip = true),
            )
        },
        popTransitionSpec = {
            ContentTransform(
                targetContentEnter = slideInHorizontally(
                    animationSpec = tween(durationMillis = 180, easing = FastOutSlowInEasing),
                ) { fullWidth -> -fullWidth / 4 },
                initialContentExit = slideOutHorizontally(
                    animationSpec = tween(durationMillis = 180, easing = FastOutSlowInEasing),
                ) { fullWidth -> fullWidth },
                targetContentZIndex = 1f,
                sizeTransform = SizeTransform(clip = true),
            )
        },
        predictivePopTransitionSpec = { _ ->
            ContentTransform(
                targetContentEnter = slideInHorizontally(
                    animationSpec = tween(durationMillis = 180, easing = FastOutSlowInEasing),
                ) { fullWidth -> -fullWidth / 4 },
                initialContentExit = slideOutHorizontally(
                    animationSpec = tween(durationMillis = 180, easing = FastOutSlowInEasing),
                ) { fullWidth -> fullWidth },
                targetContentZIndex = 1f,
                sizeTransform = SizeTransform(clip = true),
            )
        },
        entryProvider = entryProvider {
            entry<VitroDestination.Library> {
                LibraryScreen(
                    viewModel = libraryViewModel,
                    packageStore = appGraph.packageStore,
                    paths = appGraph.paths,
                    thumbnailCache = appGraph.thumbnailCache,
                    gridColumns = gridColumns,
                    horizontalPadding = horizontalPadding,
                    onOpenStudio = { packageId, presetId ->
                        backStack.add(VitroDestination.Studio(packageId = packageId, presetId = presetId))
                    },
                    onOpenSettings = {
                        settingsViewModel.refresh()
                        backStack.add(VitroDestination.Settings)
                    },
                )
            }

            entry<VitroDestination.Studio> { destination ->
                val context = LocalContext.current
                val entryOwner = remember(entryStoreHolder, destination) {
                    entryStoreHolder.getOrCreateOwner(destination)
                }
                DisposableEffect(entryStoreHolder, destination) {
                    onDispose {
                        if (destination !in backStack) {
                            entryStoreHolder.clearStore(destination)
                        }
                    }
                }
                val studioViewModel: StudioViewModel = viewModel(
                    viewModelStoreOwner = entryOwner,
                    key = "${destination.packageId}:${destination.presetId.orEmpty()}",
                    factory = remember(appGraph, destination.packageId, destination.presetId, context) {
                        StudioViewModel.factory(
                            context = context,
                            packageId = destination.packageId,
                            presetId = destination.presetId,
                            packageStore = appGraph.packageStore,
                            presetStore = appGraph.presetStore,
                            settingsStore = appGraph.settingsStore,
                            activeConfigStore = appGraph.activeConfigStore,
                        )
                    },
                )
                StudioScreen(
                    viewModel = studioViewModel,
                    onBack = {
                        if (backStack.size > 1) {
                            backStack.removeLastOrNull()
                        }
                    },
                )
            }

            entry<VitroDestination.Settings> {
                SettingsScreen(
                    viewModel = settingsViewModel,
                    packageStore = appGraph.packageStore,
                    horizontalPadding = horizontalPadding,
                    onBack = {
                        if (backStack.size > 1) {
                            backStack.removeLastOrNull()
                        }
                        libraryViewModel.refreshAll()
                    },
                )
            }
        },
    )
}
