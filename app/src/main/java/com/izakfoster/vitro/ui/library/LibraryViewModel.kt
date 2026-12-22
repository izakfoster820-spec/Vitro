package com.izakfoster.vitro.ui.library

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.izakfoster.vitro.data.ActiveConfigStore
import com.izakfoster.vitro.data.PresetStore
import com.izakfoster.vitro.data.UserPreset
import com.izakfoster.vitro.data.WallpaperState
import com.izakfoster.vitro.data.WallpaperStatus
import com.izakfoster.vitro.data.WallpaperStatusStore
import com.izakfoster.vitro.pkg.ImportResult
import com.izakfoster.vitro.pkg.PackageImporter
import com.izakfoster.vitro.pkg.PackageStore
import com.izakfoster.vitro.pkg.PendingReplace
import com.izakfoster.vitro.pkg.model.ImportError
import com.izakfoster.vitro.pkg.model.InstalledPackage
import com.izakfoster.vitro.pkg.model.Manifest
import com.izakfoster.vitro.pkg.model.Stage
import com.izakfoster.vitro.ui.common.ImportSummaryEntry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class LibraryTab {
    PACKAGES,
    PRESETS,
}

data class SavedPresetItem(
    val preset: UserPreset,
    val packageName: String?,
    val isOrphaned: Boolean,
)

data class ImportProgress(
    val current: Int,
    val total: Int,
    val currentLabel: String,
)

data class PendingReplaceUi(
    val existing: InstalledPackage,
    val incoming: Manifest,
    val isActiveWallpaper: Boolean,
)

data class LibraryUiState(
    val packages: List<InstalledPackage> = emptyList(),
    val presets: List<SavedPresetItem> = emptyList(),
    val activePackageId: String? = null,
    val wallpaperStatus: WallpaperStatus? = null,
    val showStatusBanner: Boolean = false,
    val selectedTab: LibraryTab = LibraryTab.PACKAGES,
    val isImporting: Boolean = false,
    val importProgress: ImportProgress? = null,
    val pendingReplace: PendingReplaceUi? = null,
    val activeErrorDialog: ImportError? = null,
    val importSummary: List<ImportSummaryEntry>? = null,
    val pendingDeletePackage: InstalledPackage? = null,
    val showStatusDetails: Boolean = false,
    val snackbarMessage: String? = null,
    val glRenderer: String? = null,
)

/**
 * Pure-JVM-testable state holder for [LibraryScreen].
 * Serializes multi-file import queues sequentially and coordinates replace/delete confirmations.
 */
class LibraryViewModel(
    private val packageStore: PackageStore,
    private val packageImporter: PackageImporter,
    private val presetStore: PresetStore,
    private val activeConfigStore: ActiveConfigStore,
    private val wallpaperStatusStore: WallpaperStatusStore,
    private val glRendererProvider: () -> String?,
    private val onPackageMutated: (String) -> Unit = {},
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : ViewModel() {

    private val _uiState = MutableStateFlow(LibraryUiState())
    val uiState: StateFlow<LibraryUiState> = _uiState.asStateFlow()

    private val importQueue = Channel<List<StagedImportItem>>(capacity = Channel.UNLIMITED)
    private var activeReplaceDecision: CompletableDeferred<Boolean>? = null
    private var activePendingReplace: PendingReplace? = null

    init {
        refreshAll()
        viewModelScope.launch {
            for (batch in importQueue) {
                processImportBatch(batch)
            }
        }
    }

    fun selectTab(tab: LibraryTab) {
        _uiState.update { it.copy(selectedTab = tab) }
    }

    fun refreshAll() {
        viewModelScope.launch {
            val loaded = withContext(ioDispatcher) { loadSnapshot() }
            applySnapshot(loaded)
        }
    }

    fun refreshStatus() {
        viewModelScope.launch {
            val (status, activeId, glRenderer) = withContext(ioDispatcher) {
                val readStatus = wallpaperStatusStore.read()
                val readActiveId = activeConfigStore.read()?.packageId
                Triple(readStatus, readActiveId, resolveGlRenderer(readStatus))
            }
            _uiState.update { state ->
                state.copy(
                    wallpaperStatus = status,
                    activePackageId = activeId,
                    showStatusBanner = shouldShowStatusBanner(status, state.packages.isEmpty()),
                    glRenderer = glRenderer,
                )
            }
        }
    }

    fun enqueueStagedImports(items: List<StagedImportItem>) {
        if (items.isEmpty()) return
        importQueue.trySend(items)
    }

    fun confirmReplace() {
        activeReplaceDecision?.complete(true)
    }

    fun cancelReplace() {
        activeReplaceDecision?.complete(false)
    }

    fun openErrorDialog(error: ImportError) {
        _uiState.update { it.copy(activeErrorDialog = error) }
    }

    fun dismissErrorDialog() {
        _uiState.update { it.copy(activeErrorDialog = null) }
    }

    fun dismissImportSummary() {
        _uiState.update { it.copy(importSummary = null) }
    }

    fun openStatusDetails() {
        _uiState.update { it.copy(showStatusDetails = true) }
    }

    fun dismissStatusDetails() {
        _uiState.update { it.copy(showStatusDetails = false) }
    }

    fun clearSnackbar() {
        _uiState.update { it.copy(snackbarMessage = null) }
    }

    fun showMessage(message: String) {
        _uiState.update { it.copy(snackbarMessage = message) }
    }

    fun requestDeletePackage(pkg: InstalledPackage) {
        _uiState.update { it.copy(pendingDeletePackage = pkg) }
    }

    fun dismissDeletePackage() {
        _uiState.update { it.copy(pendingDeletePackage = null) }
    }

    fun confirmDeletePackage() {
        val target = _uiState.value.pendingDeletePackage ?: return
        _uiState.update { it.copy(pendingDeletePackage = null) }
        viewModelScope.launch {
            val (deleted, snapshot) = withContext(ioDispatcher) {
                val ok = packageStore.deletePackage(target.id)
                if (ok) {
                    onPackageMutated(target.id)
                    if (activeConfigStore.read()?.packageId == target.id) {
                        activeConfigStore.clear(notify = true)
                    }
                }
                ok to loadSnapshot()
            }
            applySnapshot(snapshot)
            _uiState.update { state ->
                state.copy(
                    snackbarMessage = if (deleted) {
                        "Deleted ${target.manifest.name}"
                    } else {
                        "Could not delete ${target.manifest.name}"
                    },
                )
            }
        }
    }

    fun deletePreset(presetId: String) {
        viewModelScope.launch {
            val (deleted, snapshot) = withContext(ioDispatcher) {
                val ok = presetStore.delete(presetId)
                ok to loadSnapshot()
            }
            applySnapshot(snapshot)
            if (deleted) {
                _uiState.update { it.copy(snackbarMessage = "Deleted preset") }
            }
        }
    }

    private suspend fun processImportBatch(batch: List<StagedImportItem>) {
        val results = ArrayList<ImportSummaryEntry>(batch.size)
        _uiState.update {
            it.copy(
                isImporting = true,
                importProgress = ImportProgress(1, batch.size, batch.first().displayName),
            )
        }

        try {
            batch.forEachIndexed { index, item ->
                _uiState.update {
                    it.copy(
                        importProgress = ImportProgress(index + 1, batch.size, item.displayName),
                    )
                }
                val entry = when (item) {
                    is StagedImportItem.PreFailed -> ImportSummaryEntry.Failed(
                        label = item.displayName,
                        error = item.error,
                    )
                    is StagedImportItem.Ready -> processReadyItem(item)
                }
                results.add(entry)
            }
        } finally {
            activePendingReplace?.cancel()
            activePendingReplace = null
            activeReplaceDecision = null
            val snapshot = withContext(ioDispatcher) { loadSnapshot() }
            applySnapshot(snapshot)
            _uiState.update { state ->
                val only = results.singleOrNull()
                when {
                    only is ImportSummaryEntry.Failed -> state.copy(
                        isImporting = false,
                        importProgress = null,
                        pendingReplace = null,
                        activeErrorDialog = only.error,
                    )
                    results.size > 1 || results.any {
                        it is ImportSummaryEntry.Failed ||
                            (it is ImportSummaryEntry.Succeeded && it.warnings.isNotEmpty())
                    } -> state.copy(
                        isImporting = false,
                        importProgress = null,
                        pendingReplace = null,
                        importSummary = results,
                    )
                    only is ImportSummaryEntry.Succeeded -> state.copy(
                        isImporting = false,
                        importProgress = null,
                        pendingReplace = null,
                        snackbarMessage = if (only.replaced) {
                            "Replaced ${only.label}"
                        } else {
                            "Installed ${only.label}"
                        },
                    )
                    else -> state.copy(
                        isImporting = false,
                        importProgress = null,
                        pendingReplace = null,
                    )
                }
            }
        }
    }

    private suspend fun processReadyItem(item: StagedImportItem.Ready): ImportSummaryEntry {
        val importResult = try {
            withContext(ioDispatcher) {
                packageImporter.importArchive(item.tempFile)
            }
        } catch (t: Throwable) {
            ImportResult.Failed(
                ImportError(
                    code = "E700",
                    stage = Stage.TRIAL,
                    message = "Import failed unexpectedly: ${t.message ?: t.javaClass.simpleName}.",
                    file = item.displayName,
                    rawLog = t.stackTraceToString(),
                ),
            )
        } finally {
            item.tempFile.delete()
        }

        return when (importResult) {
            is ImportResult.Installed -> {
                onPackageMutated(importResult.installedPackage.id)
                ImportSummaryEntry.Succeeded(
                    label = importResult.installedPackage.manifest.name,
                    replaced = importResult.replaced,
                    warnings = importResult.warnings,
                )
            }
            is ImportResult.Failed -> ImportSummaryEntry.Failed(
                label = item.displayName,
                error = importResult.error,
            )
            is ImportResult.NeedsReplaceConfirmation -> handleReplaceConfirmation(importResult)
        }
    }

    private suspend fun handleReplaceConfirmation(
        result: ImportResult.NeedsReplaceConfirmation,
    ): ImportSummaryEntry {
        val isActive = withContext(ioDispatcher) {
            activeConfigStore.read()?.packageId == result.existing.id
        }
        val decision = CompletableDeferred<Boolean>()
        activeReplaceDecision = decision
        activePendingReplace = result.pendingInstall

        _uiState.update {
            it.copy(
                pendingReplace = PendingReplaceUi(
                    existing = result.existing,
                    incoming = result.incoming,
                    isActiveWallpaper = isActive,
                ),
            )
        }

        val confirmed = try {
            decision.await()
        } finally {
            _uiState.update { it.copy(pendingReplace = null) }
            activeReplaceDecision = null
            activePendingReplace = null
        }

        if (!confirmed) {
            withContext(ioDispatcher) { result.pendingInstall.cancel() }
            return ImportSummaryEntry.Cancelled(label = result.incoming.name)
        }

        return when (val swap = withContext(ioDispatcher) {
            val outcome = result.pendingInstall.confirmReplace()
            if (outcome is ImportResult.Installed) {
                val pkgId = outcome.installedPackage.id
                onPackageMutated(pkgId)
                val active = activeConfigStore.read()
                if (active?.packageId == pkgId) {
                    activeConfigStore.write(active, notify = true)
                }
            }
            outcome
        }) {
            is ImportResult.Installed -> ImportSummaryEntry.Succeeded(
                label = swap.installedPackage.manifest.name,
                replaced = true,
                warnings = swap.warnings,
            )
            is ImportResult.Failed -> ImportSummaryEntry.Failed(
                label = result.incoming.name,
                error = swap.error,
            )
            is ImportResult.NeedsReplaceConfirmation -> ImportSummaryEntry.Failed(
                label = result.incoming.name,
                error = ImportError(
                    code = "E700",
                    stage = Stage.TRIAL,
                    message = "Unexpected package collision during replace.",
                ),
            )
        }
    }

    override fun onCleared() {
        importQueue.close()
        activeReplaceDecision?.complete(false)
        activePendingReplace?.cancel()
        activePendingReplace = null
        activeReplaceDecision = null
        super.onCleared()
    }

    private fun loadSnapshot(): LibrarySnapshot {
        val packages = packageStore.listInstalled()
        val packageNamesById = packages.associate { it.id to it.manifest.name }
        val presets = presetStore.listAll().map { preset ->
            val pkgName = packageNamesById[preset.packageId]
            SavedPresetItem(
                preset = preset,
                packageName = pkgName,
                isOrphaned = pkgName == null,
            )
        }
        val activePackageId = activeConfigStore.read()?.packageId
        val status = wallpaperStatusStore.read()
        val glRenderer = resolveGlRenderer(status)
        return LibrarySnapshot(
            packages = packages,
            presets = presets,
            activePackageId = activePackageId,
            wallpaperStatus = status,
            glRenderer = glRenderer,
        )
    }

    private fun applySnapshot(snapshot: LibrarySnapshot) {
        _uiState.update { state ->
            state.copy(
                packages = snapshot.packages,
                presets = snapshot.presets,
                activePackageId = snapshot.activePackageId,
                wallpaperStatus = snapshot.wallpaperStatus,
                showStatusBanner = shouldShowStatusBanner(
                    snapshot.wallpaperStatus,
                    snapshot.packages.isEmpty(),
                ),
                glRenderer = snapshot.glRenderer,
            )
        }
    }

    private fun resolveGlRenderer(status: WallpaperStatus?): String? {
        return status?.glRenderer?.takeIf { it.isNotBlank() }
            ?: glRendererProvider()?.takeIf { it.isNotBlank() }
    }

    private data class LibrarySnapshot(
        val packages: List<InstalledPackage>,
        val presets: List<SavedPresetItem>,
        val activePackageId: String?,
        val wallpaperStatus: WallpaperStatus?,
        val glRenderer: String?,
    )

    companion object {
        internal fun shouldShowStatusBanner(
            status: WallpaperStatus?,
            hasNoPackages: Boolean,
        ): Boolean {
            if (status == null) return false
            if (status.state == WallpaperState.OK) return false
            if (hasNoPackages &&
                status.state == WallpaperState.SAFE_MODE &&
                status.reason == WallpaperStatus.REASON_NO_PACKAGE
            ) {
                return false
            }
            return true
        }

        fun factory(
            packageStore: PackageStore,
            packageImporter: PackageImporter,
            presetStore: PresetStore,
            activeConfigStore: ActiveConfigStore,
            wallpaperStatusStore: WallpaperStatusStore,
            glRendererProvider: () -> String?,
            onPackageMutated: (String) -> Unit,
        ): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                return LibraryViewModel(
                    packageStore = packageStore,
                    packageImporter = packageImporter,
                    presetStore = presetStore,
                    activeConfigStore = activeConfigStore,
                    wallpaperStatusStore = wallpaperStatusStore,
                    glRendererProvider = glRendererProvider,
                    onPackageMutated = onPackageMutated,
                ) as T
            }
        }
    }
}
