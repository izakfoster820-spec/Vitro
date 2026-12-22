package com.izakfoster.vitro.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.izakfoster.vitro.data.ActiveConfigStore
import com.izakfoster.vitro.data.SettingsStore
import com.izakfoster.vitro.data.VitroSettings
import com.izakfoster.vitro.data.WallpaperStatusStore
import com.izakfoster.vitro.gl.TierProfile
import com.izakfoster.vitro.pkg.PackageStore
import com.izakfoster.vitro.pkg.model.InstalledPackage
import com.izakfoster.vitro.signals.PowerDecision
import com.izakfoster.vitro.signals.PowerGovernor
import com.izakfoster.vitro.signals.PowerSnapshot
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

data class SettingsUiState(
    val settings: VitroSettings = VitroSettings.DEFAULT,
    val powerDecision: PowerDecision = PowerDecision(
        effectiveTier = TierProfile.BALANCED,
        governorCap = null,
        reason = null,
    ),
    val packages: List<InstalledPackage> = emptyList(),
    val totalStorageBytes: Long = 0L,
    val activePackageId: String? = null,
    val glRenderer: String? = null,
    val hdrFormat: String? = null,
    val pendingDeletePackage: InstalledPackage? = null,
    val snackbarMessage: String? = null,
)

/**
 * Pure-JVM-testable state holder for [SettingsScreen].
 * Every setting change atomically persists `settings.json` and emits `ACTION_RELOAD_CONFIG`.
 */
class SettingsViewModel(
    private val settingsStore: SettingsStore,
    private val packageStore: PackageStore,
    private val activeConfigStore: ActiveConfigStore,
    private val wallpaperStatusStore: WallpaperStatusStore,
    private val powerGovernor: PowerGovernor,
    private val glRendererProvider: () -> String?,
    private val onPackageMutated: (String) -> Unit = {},
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : ViewModel() {

    private val _uiState = MutableStateFlow(SettingsUiState())
    val uiState: StateFlow<SettingsUiState> = _uiState.asStateFlow()

    private var lastPowerSnapshot: PowerSnapshot = PowerSnapshot()
    private var gyroPersistJob: Job? = null

    init {
        refresh()
    }

    fun refresh() {
        viewModelScope.launch {
            val loaded = withContext(ioDispatcher) { loadSnapshot() }
            _uiState.update { state ->
                val decision = powerGovernor.evaluate(
                    userTier = loaded.settings.tier,
                    autoBattery = loaded.settings.autoBattery,
                    snapshot = lastPowerSnapshot,
                )
                state.copy(
                    settings = loaded.settings,
                    powerDecision = decision,
                    packages = loaded.packages,
                    totalStorageBytes = loaded.packages.sumOf { it.sizeBytes },
                    activePackageId = loaded.activePackageId,
                    glRenderer = loaded.glRenderer,
                    hdrFormat = loaded.hdrFormat,
                )
            }
        }
    }

    fun updatePowerSnapshot(snapshot: PowerSnapshot) {
        lastPowerSnapshot = snapshot
        _uiState.update { state ->
            state.copy(
                powerDecision = powerGovernor.evaluate(
                    userTier = state.settings.tier,
                    autoBattery = state.settings.autoBattery,
                    snapshot = snapshot,
                ),
            )
        }
    }

    fun setTier(tier: TierProfile) {
        updateSetting { it.copy(tier = tier) }
    }

    fun setAutoBattery(enabled: Boolean) {
        updateSetting { it.copy(autoBattery = enabled) }
    }

    fun setLauncherScroll(enabled: Boolean) {
        updateSetting { it.copy(launcherScroll = enabled) }
    }

    fun setGyroSensitivity(value: Float, immediate: Boolean = false) {
        val clamped = value.takeIf { it.isFinite() }?.coerceIn(MIN_GYRO_SENSITIVITY, MAX_GYRO_SENSITIVITY)
            ?: 1.0f
        _uiState.update { it.copy(settings = it.settings.copy(gyroSensitivity = clamped)) }
        gyroPersistJob?.cancel()
        if (immediate) {
            persistGyroSensitivity(clamped)
        } else {
            gyroPersistJob = viewModelScope.launch {
                delay(GYRO_DEBOUNCE_MS)
                persistGyroSensitivity(clamped)
            }
        }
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
            _uiState.update { state ->
                state.copy(
                    packages = snapshot.packages,
                    totalStorageBytes = snapshot.packages.sumOf { it.sizeBytes },
                    activePackageId = snapshot.activePackageId,
                    snackbarMessage = if (deleted) {
                        "Deleted ${target.manifest.name}"
                    } else {
                        "Could not delete ${target.manifest.name}"
                    },
                )
            }
        }
    }

    fun showMessage(message: String) {
        _uiState.update { it.copy(snackbarMessage = message) }
    }

    fun clearSnackbar() {
        _uiState.update { it.copy(snackbarMessage = null) }
    }

    private fun updateSetting(transform: (VitroSettings) -> VitroSettings) {
        _uiState.update { state ->
            val optimistic = transform(state.settings)
            val decision = powerGovernor.evaluate(
                userTier = optimistic.tier,
                autoBattery = optimistic.autoBattery,
                snapshot = lastPowerSnapshot,
            )
            state.copy(settings = optimistic, powerDecision = decision)
        }
        viewModelScope.launch {
            val persisted = withContext(ioDispatcher) {
                settingsStore.update(notify = true, transform = transform)
            }
            _uiState.update { state ->
                state.copy(
                    settings = persisted,
                    powerDecision = powerGovernor.evaluate(
                        userTier = persisted.tier,
                        autoBattery = persisted.autoBattery,
                        snapshot = lastPowerSnapshot,
                    ),
                )
            }
        }
    }

    private fun persistGyroSensitivity(value: Float) {
        viewModelScope.launch {
            val persisted = withContext(ioDispatcher) {
                settingsStore.update(notify = true) { current ->
                    current.copy(gyroSensitivity = value)
                }
            }
            _uiState.update { it.copy(settings = persisted) }
        }
    }

    private fun loadSnapshot(): SettingsSnapshot {
        val settings = settingsStore.read()
        val packages = packageStore.listInstalled()
        val activePackageId = activeConfigStore.read()?.packageId
        val status = wallpaperStatusStore.read()
        val glRenderer = status?.glRenderer?.takeIf { it.isNotBlank() }
            ?: glRendererProvider()?.takeIf { it.isNotBlank() }
        val hdrFormat = status?.hdrFormat?.takeIf { it.isNotBlank() }
        return SettingsSnapshot(
            settings = settings,
            packages = packages,
            activePackageId = activePackageId,
            glRenderer = glRenderer,
            hdrFormat = hdrFormat,
        )
    }

    private data class SettingsSnapshot(
        val settings: VitroSettings,
        val packages: List<InstalledPackage>,
        val activePackageId: String?,
        val glRenderer: String?,
        val hdrFormat: String?,
    )

    companion object {
        const val MIN_GYRO_SENSITIVITY: Float = 0.0f
        const val MAX_GYRO_SENSITIVITY: Float = 2.0f
        private const val GYRO_DEBOUNCE_MS: Long = 120L

        fun formatBytes(bytes: Long): String {
            val safe = bytes.coerceAtLeast(0L)
            return when {
                safe < 1024L -> "$safe B"
                safe < 1024L * 1024L -> String.format(Locale.US, "%.1f KB", safe / 1024.0)
                else -> String.format(Locale.US, "%.2f MB", safe / (1024.0 * 1024.0))
            }
        }

        fun factory(
            settingsStore: SettingsStore,
            packageStore: PackageStore,
            activeConfigStore: ActiveConfigStore,
            wallpaperStatusStore: WallpaperStatusStore,
            powerGovernor: PowerGovernor,
            glRendererProvider: () -> String?,
            onPackageMutated: (String) -> Unit,
        ): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                return SettingsViewModel(
                    settingsStore = settingsStore,
                    packageStore = packageStore,
                    activeConfigStore = activeConfigStore,
                    wallpaperStatusStore = wallpaperStatusStore,
                    powerGovernor = powerGovernor,
                    glRendererProvider = glRendererProvider,
                    onPackageMutated = onPackageMutated,
                ) as T
            }
        }
    }
}
