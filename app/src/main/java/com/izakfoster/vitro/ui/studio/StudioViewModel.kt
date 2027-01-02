package com.izakfoster.vitro.ui.studio

import android.app.WallpaperManager
import android.content.ComponentName
import android.content.Context
import android.hardware.display.DisplayManager
import android.view.Display
import android.view.Surface
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.izakfoster.vitro.BuildConfig
import com.izakfoster.vitro.core.Clock
import com.izakfoster.vitro.core.SystemClock
import com.izakfoster.vitro.data.ActiveConfig
import com.izakfoster.vitro.data.ActiveConfigStore
import com.izakfoster.vitro.data.PresetStore
import com.izakfoster.vitro.data.SettingsStore
import com.izakfoster.vitro.data.UserPreset
import com.izakfoster.vitro.data.ValueResolver
import com.izakfoster.vitro.debug.Stage23bExperimentLogger
import com.izakfoster.vitro.debug.Stage23bLifecycleTracker
import com.izakfoster.vitro.gl.FrameStats
import com.izakfoster.vitro.gl.RenderConfig
import com.izakfoster.vitro.gl.RenderThread
import com.izakfoster.vitro.gl.TierProfile
import com.izakfoster.vitro.pkg.PackageStore
import com.izakfoster.vitro.pkg.model.BuiltInPreset
import com.izakfoster.vitro.pkg.model.LoadedPackage
import com.izakfoster.vitro.pkg.model.Manifest
import com.izakfoster.vitro.pkg.model.ParamSpec
import com.izakfoster.vitro.pkg.model.PostOverrides
import com.izakfoster.vitro.pkg.model.StrictJsonPrimitives
import com.izakfoster.vitro.signals.DisplayRotation
import com.izakfoster.vitro.signals.LockSignal
import com.izakfoster.vitro.signals.LockState
import com.izakfoster.vitro.signals.MotionFilter
import com.izakfoster.vitro.signals.MotionSource
import com.izakfoster.vitro.signals.PowerGovernor
import com.izakfoster.vitro.signals.PowerSnapshot
import com.izakfoster.vitro.signals.PowerSource
import com.izakfoster.vitro.signals.SpringPhysics
import com.izakfoster.vitro.signals.ThermalStatus
import com.izakfoster.vitro.signals.UniformInputs
import com.izakfoster.vitro.wallpaper.VitroWallpaperService
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import java.io.Closeable
import java.math.BigDecimal
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.pow
import kotlin.math.round
import kotlin.math.roundToInt

/**
 * Minimal seam over [RenderThread] so [StudioViewModel] can be unit-tested on pure JVM
 * without EGL/Surface dependencies while keeping the production adapter 1:1 with [RenderThread].
 */
interface StudioRenderer {
    val stats: StateFlow<FrameStats>
    var inputSampler: ((Long) -> UniformInputs)?
    fun attachSurface(surface: Surface, width: Int, height: Int)
    fun resize(width: Int, height: Int)
    fun setGate(open: Boolean)
    fun applyConfig(config: RenderConfig)
    fun detachSurfaceBlocking(timeoutMs: Long = 1000L)
    fun release()
}

private class RenderThreadStudioRenderer(
    private val thread: RenderThread,
) : StudioRenderer {
    override val stats: StateFlow<FrameStats>
        get() = thread.stats

    override var inputSampler: ((Long) -> UniformInputs)?
        get() = thread.inputSampler
        set(value) {
            thread.inputSampler = value
        }

    override fun attachSurface(surface: Surface, width: Int, height: Int) {
        thread.attachSurface(surface, width, height)
    }

    override fun resize(width: Int, height: Int) {
        thread.resize(width, height)
    }

    override fun setGate(open: Boolean) {
        thread.setGate(open)
    }

    override fun applyConfig(config: RenderConfig) {
        thread.applyConfig(config)
    }

    override fun detachSurfaceBlocking(timeoutMs: Long) {
        thread.detachSurfaceBlocking(timeoutMs)
    }

    override fun release() {
        thread.release()
    }
}

interface StudioMotionController : Closeable {
    fun setActive(active: Boolean)
}

private class AndroidStudioMotionController(
    private val source: MotionSource,
) : StudioMotionController {
    override fun setActive(active: Boolean) {
        source.setActive(active)
    }

    override fun close() {
        source.close()
    }
}

interface StudioPowerObserver : Closeable {
    val snapshot: StateFlow<PowerSnapshot>
    fun start()
}

private class AndroidStudioPowerObserver(
    private val source: PowerSource,
) : StudioPowerObserver {
    override val snapshot: StateFlow<PowerSnapshot>
        get() = source.snapshot

    override fun start() {
        source.start()
    }

    override fun close() {
        source.close()
    }
}

data class StudioStatusBanner(
    val message: String,
    val isError: Boolean = false,
)

data class StudioState(
    val isLoading: Boolean = true,
    val loadError: String? = null,
    val packageId: String = "",
    val manifest: Manifest? = null,
    val sourcePresetId: String? = null,
    val sourcePresetName: String? = null,
    val selectedBuiltInPresetName: String? = null,
    val selectedUserPresetId: String? = null,
    val userPresets: List<UserPreset> = emptyList(),
    /**
     * Canonical in-memory parameter values keyed by `param.id`.
     * Enum values are strictly stored by option label, colors as uppercase `#RRGGBB`.
     */
    val values: Map<String, JsonElement> = emptyMap(),
    val postOverrides: PostOverrides = PostOverrides(),
    val userTier: TierProfile = TierProfile.BALANCED,
    val autoBattery: Boolean = true,
    val gyroSensitivity: Float = 1.0f,
    val effectiveTier: TierProfile = TierProfile.BALANCED,
    val governorReason: String? = null,
    val thermalStatus: ThermalStatus = ThermalStatus.UNAVAILABLE,
    val diagnosticsVisible: Boolean = false,
    val isWakeSimulating: Boolean = false,
    val isUnlockSimulating: Boolean = false,
    val isSavingPreset: Boolean = false,
    val isApplyingWallpaper: Boolean = false,
    val statusBanner: StudioStatusBanner? = null,
) {
    val exposure: Float
        get() = postOverrides.exposure ?: manifest?.post?.exposure ?: 1.0f

    val bloomIntensity: Float
        get() = postOverrides.bloomIntensity ?: manifest?.post?.bloom?.intensity ?: 0.5f

    val bloomThreshold: Float
        get() = postOverrides.bloomThreshold ?: manifest?.post?.bloom?.threshold ?: 1.0f

    fun floatValue(spec: ParamSpec.FloatParam): Float {
        return StrictJsonPrimitives.asFiniteFloatOrNull(values[spec.id])
            ?.coerceIn(spec.min, spec.max)
            ?: spec.default
    }

    fun colorHex(spec: ParamSpec.ColorParam): String {
        val raw = StrictJsonPrimitives.asStringOrNull(values[spec.id])
        return if (raw != null && StrictJsonPrimitives.isValidHexColor(raw)) {
            raw.uppercase(Locale.ROOT)
        } else {
            spec.default.uppercase(Locale.ROOT)
        }
    }

    fun boolValue(spec: ParamSpec.BoolParam): Boolean {
        return StrictJsonPrimitives.asBooleanOrNull(values[spec.id]) ?: spec.default
    }

    fun enumLabel(spec: ParamSpec.EnumParam): String {
        val raw = StrictJsonPrimitives.asStringOrNull(values[spec.id])
        return if (raw != null && raw in spec.options) raw else spec.default
    }
}

sealed interface StudioEvent {
    data class WallpaperAppliedInPlace(val revision: Long) : StudioEvent
    data object LaunchWallpaperPicker : StudioEvent
    data class PresetSaved(val preset: UserPreset) : StudioEvent
}

/**
 * Entry-scoped ViewModel owning the private Studio [StudioRenderer] (`RenderThread`),
 * [LockSignal], [MotionFilter]/[StudioMotionController], and [StudioPowerObserver]/[PowerGovernor] (§3.1, §5.1).
 *
 * Parameter edits mutate only in-memory [StudioState], resolve via [ValueResolver], and send a
 * conflated [RenderConfig] reusing the exact same [LoadedPackage] instance (zero disk I/O, zero
 * shader recompilation during edits).
 */
class StudioViewModel(
    private val packageId: String,
    private val initialPresetId: String?,
    private val packageStore: PackageStore,
    private val presetStore: PresetStore,
    private val settingsStore: SettingsStore,
    private val activeConfigStore: ActiveConfigStore,
    val previewRenderer: StudioRenderer,
    private val motionFilter: MotionFilter,
    private val motionController: StudioMotionController,
    private val powerObserver: StudioPowerObserver,
    private val powerGovernor: PowerGovernor = PowerGovernor(),
    private val isVitroActiveWallpaper: () -> Boolean,
    private val displayRotationProvider: () -> DisplayRotation = { DisplayRotation.ROTATION_0 },
    private val onDisplayIdChanged: (Int) -> Unit = {},
    private val clock: Clock = SystemClock,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val experimentTracker: Stage23bLifecycleTracker? = null,
) : ViewModel() {

    private val lockSignal = LockSignal(clock = clock, initialState = LockState.Unlocked)
    private val springPhysics = SpringPhysics()
    private val lockSampleBuf = FloatArray(3)
    private val gyroSampleBuf = FloatArray(2)
    private val physicsDriveSampleBuf = FloatArray(2)
    private val physicsSampleBuf = FloatArray(2)

    private val _uiState = MutableStateFlow(StudioState(packageId = packageId))
    val uiState: StateFlow<StudioState> = _uiState.asStateFlow()

    val frameStats: StateFlow<FrameStats>
        get() = previewRenderer.stats

    private val _events = MutableSharedFlow<StudioEvent>(extraBufferCapacity = 8)
    val events: SharedFlow<StudioEvent> = _events.asSharedFlow()

    @Volatile
    private var currentGyroSensitivity: Float = 1.0f

    @Volatile
    private var isResumed: Boolean = false

    private var cachedLoadedPackage: LoadedPackage? = null
    private var configRevision: Long = 0L
    private var wakeBadgeJob: Job? = null
    private var unlockBadgeJob: Job? = null
    private var powerStarted: Boolean = false
    private val displaySyncGeneration = AtomicLong(0L)

    init {
        previewRenderer.inputSampler = { nowNanos ->
            sampleInputs(nowNanos)
        }
        observePower()
        load()
    }

    private fun sampleInputs(nowNanos: Long): UniformInputs {
        lockSignal.sampleAt(nowNanos, lockSampleBuf)
        motionFilter.sampleAt(
            nowNanos = nowNanos,
            sensitivity = currentGyroSensitivity,
            rotation = displayRotationProvider(),
            gyroOut = gyroSampleBuf,
            physicsDriveOut = physicsDriveSampleBuf,
        )
        if (currentGyroSensitivity > 0f) {
            springPhysics.sampleDriveAt(
                nowNanos = nowNanos,
                driveX = physicsDriveSampleBuf[0],
                driveY = physicsDriveSampleBuf[1],
                out = physicsSampleBuf,
            )
        } else {
            physicsSampleBuf[0] = 0f
            physicsSampleBuf[1] = 0f
        }
        return UniformInputs(
            gyroX = gyroSampleBuf[0],
            gyroY = gyroSampleBuf[1],
            scroll = LOCKED_SCROLL_CENTER,
            lockState = lockSampleBuf[0],
            unlockPulse = lockSampleBuf[1],
            screenOnTime = lockSampleBuf[2],
            physicsX = physicsSampleBuf[0],
            physicsY = physicsSampleBuf[1],
        )
    }

    private fun observePower() {
        viewModelScope.launch {
            powerObserver.snapshot.collect { snapshot ->
                val current = _uiState.value
                if (current.isLoading || current.manifest == null) return@collect
                val decision = powerGovernor.evaluate(
                    userTier = current.userTier,
                    autoBattery = current.autoBattery,
                    snapshot = snapshot,
                )
                val tierChanged = decision.effectiveTier != current.effectiveTier ||
                    decision.reason != current.governorReason
                val thermalChanged = snapshot.thermalStatus != current.thermalStatus
                if (tierChanged || thermalChanged) {
                    _uiState.update { state ->
                        state.copy(
                            effectiveTier = decision.effectiveTier,
                            governorReason = decision.reason,
                            thermalStatus = snapshot.thermalStatus,
                        )
                    }
                    if (tierChanged) {
                        pushRenderConfig()
                    }
                }
            }
        }
        powerObserver.start()
        powerStarted = true
    }

    private fun load() {
        viewModelScope.launch {
            val loaded = withContext(ioDispatcher) {
                val installed = packageStore.getInstalled(packageId) ?: return@withContext null
                val pkg = packageStore.loadPackage(packageId) ?: return@withContext null
                val settings = settingsStore.read()
                val preset = initialPresetId?.let { pid ->
                    presetStore.get(pid)?.takeIf { it.packageId == packageId }
                }
                val packageUserPresets = presetStore.listForPackage(packageId)
                LoadedStudioData(
                    manifest = installed.manifest,
                    loadedPackage = pkg,
                    userTier = settings.tier,
                    autoBattery = settings.autoBattery,
                    gyroSensitivity = settings.gyroSensitivity,
                    preset = preset,
                    userPresets = packageUserPresets,
                )
            }

            if (loaded == null) {
                _uiState.update {
                    it.copy(
                        isLoading = false,
                        loadError = "Package not found or could not be loaded.",
                    )
                }
                return@launch
            }

            cachedLoadedPackage = loaded.loadedPackage
            currentGyroSensitivity = loaded.gyroSensitivity
            motionController.setActive(isResumed && currentGyroSensitivity > 0f)

            val initialValues = buildCanonicalValues(
                manifest = loaded.manifest,
                builtInPreset = null,
                overrides = loaded.preset?.uniformOverrides,
            )
            val initialPost = sanitizePostOverrides(loaded.manifest, loaded.preset?.post)
            val initialPower = powerObserver.snapshot.value
            val decision = powerGovernor.evaluate(
                userTier = loaded.userTier,
                autoBattery = loaded.autoBattery,
                snapshot = initialPower,
            )

            _uiState.value = StudioState(
                isLoading = false,
                packageId = packageId,
                manifest = loaded.manifest,
                sourcePresetId = loaded.preset?.id,
                sourcePresetName = loaded.preset?.name,
                selectedBuiltInPresetName = null,
                selectedUserPresetId = loaded.preset?.id,
                userPresets = loaded.userPresets,
                values = initialValues,
                postOverrides = initialPost,
                userTier = loaded.userTier,
                autoBattery = loaded.autoBattery,
                gyroSensitivity = loaded.gyroSensitivity,
                effectiveTier = decision.effectiveTier,
                governorReason = decision.reason,
                thermalStatus = initialPower.thermalStatus,
            )
            pushRenderConfig()
        }
    }

    fun onResumeChanged(resumed: Boolean) {
        isResumed = resumed
        lockSignal.visible(resumed)
        if (!resumed) {
            springPhysics.reset()
        }
        if (BuildConfig.DEBUG) {
            experimentTracker?.onVisibilityChanged(
                visible = resumed,
                screenInteractive = null,
                surfaceValid = null,
                gateOpen = resumed,
                reason = if (resumed) "STUDIO_RESUME" else "STUDIO_PAUSE",
            )
        }
        previewRenderer.setGate(resumed)
        motionController.setActive(resumed && currentGyroSensitivity > 0f)
    }

    fun onDisplayChanged(displayId: Int) {
        onDisplayIdChanged(displayId)
    }

    internal fun registerDisplaySyncSink(): (Int) -> Unit {
        val generation = displaySyncGeneration.incrementAndGet()
        return { displayId ->
            if (generation >= displaySyncGeneration.get()) {
                onDisplayIdChanged(displayId)
            }
        }
    }

    fun onFloatParamChanged(paramId: String, rawValue: Float) {
        val manifest = _uiState.value.manifest ?: return
        val spec = manifest.params.firstOrNull { it.id == paramId } as? ParamSpec.FloatParam ?: return
        val quantized = quantizeFloat(rawValue, spec.min, spec.max, spec.step)
        updateParamValue(paramId, JsonPrimitive(quantized))
    }

    fun onColorParamChanged(paramId: String, hex: String) {
        val manifest = _uiState.value.manifest ?: return
        val spec = manifest.params.firstOrNull { it.id == paramId } as? ParamSpec.ColorParam ?: return
        val normalized = hex.trim().uppercase(Locale.ROOT)
        if (!StrictJsonPrimitives.isValidHexColor(normalized)) return
        updateParamValue(spec.id, JsonPrimitive(normalized))
    }

    fun onBoolParamChanged(paramId: String, value: Boolean) {
        val manifest = _uiState.value.manifest ?: return
        val spec = manifest.params.firstOrNull { it.id == paramId } as? ParamSpec.BoolParam ?: return
        updateParamValue(spec.id, JsonPrimitive(value))
    }

    fun onEnumParamChanged(paramId: String, optionLabel: String) {
        val manifest = _uiState.value.manifest ?: return
        val spec = manifest.params.firstOrNull { it.id == paramId } as? ParamSpec.EnumParam ?: return
        if (optionLabel !in spec.options) return
        updateParamValue(spec.id, JsonPrimitive(optionLabel))
    }

    fun onExposureChanged(value: Float) {
        val manifest = _uiState.value.manifest ?: return
        val quantized = quantizeFloat(
            value = value,
            min = ValueResolver.EXPOSURE_MIN,
            max = ValueResolver.EXPOSURE_MAX,
            step = ENGINE_EXPOSURE_STEP,
        )
        _uiState.update { state ->
            state.copy(
                postOverrides = state.postOverrides.copy(exposure = quantized),
                selectedBuiltInPresetName = null,
                selectedUserPresetId = null,
            )
        }
        if (manifest.id.isNotEmpty()) {
            pushRenderConfig()
        }
    }

    fun onBloomIntensityChanged(value: Float) {
        val quantized = quantizeFloat(
            value = value,
            min = ValueResolver.BLOOM_INTENSITY_MIN,
            max = ValueResolver.BLOOM_INTENSITY_MAX,
            step = ENGINE_BLOOM_INTENSITY_STEP,
        )
        _uiState.update { state ->
            state.copy(
                postOverrides = state.postOverrides.copy(bloomIntensity = quantized),
                selectedBuiltInPresetName = null,
                selectedUserPresetId = null,
            )
        }
        pushRenderConfig()
    }

    fun onBloomThresholdChanged(value: Float) {
        val quantized = quantizeFloat(
            value = value,
            min = ValueResolver.BLOOM_THRESHOLD_MIN,
            max = ValueResolver.BLOOM_THRESHOLD_MAX,
            step = ENGINE_BLOOM_THRESHOLD_STEP,
        )
        _uiState.update { state ->
            state.copy(
                postOverrides = state.postOverrides.copy(bloomThreshold = quantized),
                selectedBuiltInPresetName = null,
                selectedUserPresetId = null,
            )
        }
        pushRenderConfig()
    }

    fun resetParam(paramId: String) {
        val manifest = _uiState.value.manifest ?: return
        val spec = manifest.params.firstOrNull { it.id == paramId } ?: return
        updateParamValue(paramId, defaultJsonElement(spec))
    }

    fun resetExposure() {
        _uiState.update { state ->
            state.copy(
                postOverrides = state.postOverrides.copy(exposure = null),
                selectedBuiltInPresetName = null,
                selectedUserPresetId = null,
            )
        }
        pushRenderConfig()
    }

    fun resetBloomIntensity() {
        _uiState.update { state ->
            state.copy(
                postOverrides = state.postOverrides.copy(bloomIntensity = null),
                selectedBuiltInPresetName = null,
                selectedUserPresetId = null,
            )
        }
        pushRenderConfig()
    }

    fun resetBloomThreshold() {
        _uiState.update { state ->
            state.copy(
                postOverrides = state.postOverrides.copy(bloomThreshold = null),
                selectedBuiltInPresetName = null,
                selectedUserPresetId = null,
            )
        }
        pushRenderConfig()
    }

    fun resetAll() {
        val manifest = _uiState.value.manifest ?: return
        _uiState.update { state ->
            state.copy(
                values = buildCanonicalValues(manifest, builtInPreset = null, overrides = null),
                postOverrides = PostOverrides(),
                selectedBuiltInPresetName = null,
                selectedUserPresetId = null,
            )
        }
        pushRenderConfig()
    }

    fun applyBuiltInPreset(presetName: String) {
        val manifest = _uiState.value.manifest ?: return
        val preset = manifest.presets.firstOrNull { it.name == presetName } ?: return
        _uiState.update { state ->
            state.copy(
                values = buildCanonicalValues(manifest, builtInPreset = preset, overrides = null),
                postOverrides = PostOverrides(),
                selectedBuiltInPresetName = preset.name,
                selectedUserPresetId = null,
            )
        }
        pushRenderConfig()
    }

    fun applyUserPreset(presetId: String) {
        val current = _uiState.value
        val manifest = current.manifest ?: return
        val preset = current.userPresets.firstOrNull { it.id == presetId } ?: return
        _uiState.update { state ->
            state.copy(
                values = buildCanonicalValues(
                    manifest = manifest,
                    builtInPreset = null,
                    overrides = preset.uniformOverrides,
                ),
                postOverrides = sanitizePostOverrides(manifest, preset.post),
                sourcePresetId = preset.id,
                sourcePresetName = preset.name,
                selectedBuiltInPresetName = null,
                selectedUserPresetId = preset.id,
            )
        }
        pushRenderConfig()
    }

    fun toggleDiagnostics() {
        _uiState.update { state ->
            state.copy(diagnosticsVisible = !state.diagnosticsVisible)
        }
    }

    fun simulateWake() {
        lockSignal.simulateWake()
        _uiState.update { it.copy(isWakeSimulating = true) }
        wakeBadgeJob?.cancel()
        wakeBadgeJob = viewModelScope.launch {
            delay(SIMULATE_WAKE_BADGE_MS)
            _uiState.update { it.copy(isWakeSimulating = false) }
        }
    }

    fun simulateUnlock() {
        lockSignal.simulateUnlock()
        _uiState.update { it.copy(isUnlockSimulating = true) }
        unlockBadgeJob?.cancel()
        unlockBadgeJob = viewModelScope.launch {
            delay(SIMULATE_UNLOCK_BADGE_MS)
            _uiState.update { it.copy(isUnlockSimulating = false) }
        }
    }

    fun dismissStatusBanner() {
        _uiState.update { it.copy(statusBanner = null) }
    }

    fun savePreset(rawName: String) {
        val current = _uiState.value
        val manifest = current.manifest ?: return
        val name = rawName.trim()
        if (name.isEmpty()) {
            _uiState.update {
                it.copy(statusBanner = StudioStatusBanner("Enter a preset name.", isError = true))
            }
            return
        }
        if (name.length > MAX_PRESET_NAME_LENGTH) {
            _uiState.update {
                it.copy(
                    statusBanner = StudioStatusBanner(
                        "Preset name must be $MAX_PRESET_NAME_LENGTH characters or fewer.",
                        isError = true,
                    ),
                )
            }
            return
        }

        val overridesSnapshot = LinkedHashMap<String, JsonElement>(current.values)
        val postSnapshot = current.postOverrides
        _uiState.update { it.copy(isSavingPreset = true, statusBanner = null) }

        viewModelScope.launch {
            val result = withContext(ioDispatcher) {
                runCatching {
                    presetStore.create(
                        name = name,
                        packageId = manifest.id,
                        uniformOverrides = overridesSnapshot,
                        post = postSnapshot,
                    )
                }
            }
            result.fold(
                onSuccess = { saved ->
                    _uiState.update { state ->
                        val updatedUserPresets = listOf(saved) + state.userPresets.filterNot { it.id == saved.id }
                        state.copy(
                            isSavingPreset = false,
                            sourcePresetId = saved.id,
                            sourcePresetName = saved.name,
                            selectedBuiltInPresetName = null,
                            selectedUserPresetId = saved.id,
                            userPresets = updatedUserPresets,
                            statusBanner = StudioStatusBanner("Saved preset \"${saved.name}\"."),
                        )
                    }
                    _events.tryEmit(StudioEvent.PresetSaved(saved))
                },
                onFailure = { error ->
                    _uiState.update { state ->
                        state.copy(
                            isSavingPreset = false,
                            statusBanner = StudioStatusBanner(
                                error.message ?: "Could not save preset.",
                                isError = true,
                            ),
                        )
                    }
                },
            )
        }
    }

    fun setAsWallpaper() {
        val current = _uiState.value
        val manifest = current.manifest ?: return
        if (current.isApplyingWallpaper) return

        val valuesSnapshot = LinkedHashMap<String, JsonElement>(current.values)
        val postSnapshot = current.postOverrides
        val sourcePresetId = current.sourcePresetId

        _uiState.update { it.copy(isApplyingWallpaper = true, statusBanner = null) }

        viewModelScope.launch {
            val result = withContext(ioDispatcher) {
                runCatching {
                    val written = activeConfigStore.write(
                        config = ActiveConfig(
                            packageId = manifest.id,
                            sourcePresetId = sourcePresetId,
                            values = valuesSnapshot,
                            post = postSnapshot,
                        ),
                        notify = true,
                    )
                    written to isVitroActiveWallpaper()
                }
            }
            result.fold(
                onSuccess = { (written, alreadyActive) ->
                    _uiState.update { state ->
                        state.copy(
                            isApplyingWallpaper = false,
                            statusBanner = if (alreadyActive) {
                                StudioStatusBanner("Live wallpaper updated.")
                            } else {
                                null
                            },
                        )
                    }
                    if (alreadyActive) {
                        _events.tryEmit(StudioEvent.WallpaperAppliedInPlace(written.revision))
                    } else {
                        _events.tryEmit(StudioEvent.LaunchWallpaperPicker)
                    }
                },
                onFailure = { error ->
                    _uiState.update { state ->
                        state.copy(
                            isApplyingWallpaper = false,
                            statusBanner = StudioStatusBanner(
                                error.message ?: "Could not apply wallpaper.",
                                isError = true,
                            ),
                        )
                    }
                },
            )
        }
    }

    internal fun currentLockState(): LockState = lockSignal.currentState()

    internal fun currentScreenOnTime(nowNanos: Long = clock.monotonicNanos()): Float =
        lockSignal.sampleScreenOnTime(nowNanos)

    private fun updateParamValue(paramId: String, value: JsonElement) {
        _uiState.update { state ->
            val updated = LinkedHashMap<String, JsonElement>(state.values)
            updated[paramId] = value
            state.copy(
                values = updated,
                selectedBuiltInPresetName = null,
                selectedUserPresetId = null,
            )
        }
        pushRenderConfig()
    }

    private fun pushRenderConfig() {
        val current = _uiState.value
        val manifest = current.manifest ?: return
        val loadedPkg = cachedLoadedPackage ?: return
        val resolved = ValueResolver.resolve(
            manifest = manifest,
            builtInPreset = null,
            overrides = current.values,
            post = current.postOverrides,
        )
        configRevision++
        previewRenderer.applyConfig(
            RenderConfig(
                loadedPackage = loadedPkg,
                paramValues = resolved.params,
                postOverride = resolved.post,
                effectiveTier = current.effectiveTier,
                governorReason = current.governorReason,
                configRevision = configRevision,
            ),
        )
    }

    override fun onCleared() {
        wakeBadgeJob?.cancel()
        unlockBadgeJob?.cancel()
        previewRenderer.inputSampler = null
        motionController.close()
        if (powerStarted) {
            powerObserver.close()
        }
        previewRenderer.release()
        if (BuildConfig.DEBUG) {
            experimentTracker?.onHostDestroyed("STUDIO_CLEARED")
        }
    }

    private data class LoadedStudioData(
        val manifest: Manifest,
        val loadedPackage: LoadedPackage,
        val userTier: TierProfile,
        val autoBattery: Boolean,
        val gyroSensitivity: Float,
        val preset: UserPreset?,
        val userPresets: List<UserPreset>,
    )

    companion object {
        const val LOCKED_SCROLL_CENTER: Float = 0.5f
        const val ENGINE_EXPOSURE_STEP: Float = 0.05f
        const val ENGINE_BLOOM_INTENSITY_STEP: Float = 0.05f
        const val ENGINE_BLOOM_THRESHOLD_STEP: Float = 0.1f
        const val MAX_PRESET_NAME_LENGTH: Int = 48
        private const val SIMULATE_WAKE_BADGE_MS: Long = 1_500L
        private const val SIMULATE_UNLOCK_BADGE_MS: Long = 1_500L

        internal fun buildCanonicalValues(
            manifest: Manifest,
            builtInPreset: BuiltInPreset?,
            overrides: Map<String, JsonElement>?,
        ): Map<String, JsonElement> {
            val out = LinkedHashMap<String, JsonElement>(manifest.params.size)
            val byId = HashMap<String, ParamSpec>(manifest.params.size)
            for (spec in manifest.params) {
                byId[spec.id] = spec
                out[spec.id] = defaultJsonElement(spec)
            }
            if (builtInPreset != null) {
                applyCanonicalLayer(out, byId, builtInPreset.values)
            }
            if (overrides != null) {
                applyCanonicalLayer(out, byId, overrides)
            }
            return out
        }

        private fun defaultJsonElement(spec: ParamSpec): JsonElement = when (spec) {
            is ParamSpec.FloatParam -> JsonPrimitive(
                quantizeFloat(spec.default, spec.min, spec.max, spec.step),
            )
            is ParamSpec.ColorParam -> JsonPrimitive(spec.default.uppercase(Locale.ROOT))
            is ParamSpec.BoolParam -> JsonPrimitive(spec.default)
            is ParamSpec.EnumParam -> JsonPrimitive(spec.default)
        }

        private fun applyCanonicalLayer(
            target: MutableMap<String, JsonElement>,
            specsById: Map<String, ParamSpec>,
            layer: Map<String, JsonElement>,
        ) {
            for ((key, element) in layer) {
                val spec = specsById[key] ?: continue
                val normalized = normalizeOverrideElement(spec, element) ?: continue
                target[key] = normalized
            }
        }

        private fun normalizeOverrideElement(spec: ParamSpec, element: JsonElement): JsonElement? = when (spec) {
            is ParamSpec.FloatParam -> {
                val f = StrictJsonPrimitives.asFiniteFloatOrNull(element) ?: return null
                JsonPrimitive(quantizeFloat(f, spec.min, spec.max, spec.step))
            }
            is ParamSpec.ColorParam -> {
                val hex = StrictJsonPrimitives.asStringOrNull(element)?.trim()?.uppercase(Locale.ROOT)
                    ?: return null
                if (!StrictJsonPrimitives.isValidHexColor(hex)) return null
                JsonPrimitive(hex)
            }
            is ParamSpec.BoolParam -> {
                val b = StrictJsonPrimitives.asBooleanOrNull(element) ?: return null
                JsonPrimitive(b)
            }
            is ParamSpec.EnumParam -> {
                val label = StrictJsonPrimitives.asStringOrNull(element) ?: return null
                if (label !in spec.options) return null
                JsonPrimitive(label)
            }
        }

        private fun sanitizePostOverrides(manifest: Manifest, overrides: PostOverrides?): PostOverrides {
            if (overrides == null) return PostOverrides()
            return PostOverrides(
                exposure = overrides.exposure
                    ?.takeIf { it.isFinite() }
                    ?.coerceIn(ValueResolver.EXPOSURE_MIN, ValueResolver.EXPOSURE_MAX)
                    ?.takeIf { it != manifest.post.exposure },
                bloomIntensity = overrides.bloomIntensity
                    ?.takeIf { it.isFinite() }
                    ?.coerceIn(ValueResolver.BLOOM_INTENSITY_MIN, ValueResolver.BLOOM_INTENSITY_MAX)
                    ?.takeIf { it != manifest.post.bloom.intensity },
                bloomThreshold = overrides.bloomThreshold
                    ?.takeIf { it.isFinite() }
                    ?.coerceIn(ValueResolver.BLOOM_THRESHOLD_MIN, ValueResolver.BLOOM_THRESHOLD_MAX)
                    ?.takeIf { it != manifest.post.bloom.threshold },
            )
        }

        internal fun quantizeFloat(value: Float, min: Float, max: Float, step: Float?): Float {
            if (!value.isFinite()) return min
            val clamped = value.coerceIn(min, max)
            if (step == null || !step.isFinite() || step <= 0f) return clamped
            val steps = ((clamped - min) / step).roundToInt()
            val quantized = min + steps * step
            val decimals = decimalPlacesForStep(step)
            val scale = 10.0.pow(decimals)
            val clean = (round(quantized.toDouble() * scale) / scale).toFloat()
            return clean.coerceIn(min, max)
        }

        internal fun decimalPlacesForStep(step: Float?): Int {
            if (step == null || !step.isFinite() || step <= 0f) return 2
            return runCatching {
                BigDecimal.valueOf(step.toDouble()).stripTrailingZeros().scale().coerceIn(0, 4)
            }.getOrDefault(2)
        }

        fun defaultIsVitroActiveWallpaper(context: Context): Boolean {
            val appContext = context.applicationContext ?: context
            return runCatching {
                val expected = ComponentName(appContext, VitroWallpaperService::class.java)
                WallpaperManager.getInstance(appContext).wallpaperInfo?.component == expected
            }.getOrDefault(false)
        }

        fun factory(
            context: Context,
            packageId: String,
            presetId: String?,
            packageStore: PackageStore,
            presetStore: PresetStore,
            settingsStore: SettingsStore,
            activeConfigStore: ActiveConfigStore,
            isVitroActiveWallpaper: () -> Boolean = { defaultIsVitroActiveWallpaper(context) },
        ): ViewModelProvider.Factory {
            val appContext = context.applicationContext ?: context
            val initialDisplayId = runCatching {
                context.display.displayId
            }.getOrDefault(Display.DEFAULT_DISPLAY)
            return object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    val displayManager = appContext.getSystemService(DisplayManager::class.java)
                    lateinit var renderThread: RenderThread
                    val displayTracker = ActiveDisplayIdTracker(
                        initialDisplayId = initialDisplayId,
                        onDisplayChanged = { renderThread.refreshDisplayRefreshRate() },
                    )
                    val powerSource = PowerSource(context = appContext)
                    val studioTracker = if (BuildConfig.DEBUG) {
                        Stage23bLifecycleTracker(
                            sessionId = Stage23bExperimentLogger.newSessionId("Studio"),
                            source = "Studio",
                        )
                    } else {
                        null
                    }
                    renderThread = RenderThread(
                        name = "VitroStudioRender",
                        displayRefreshRateSource = com.izakfoster.vitro.gl.AndroidDisplayRefreshRateSource(
                            displayManager = displayManager,
                            displayIdProvider = displayTracker::currentDisplayId,
                        ),
                        thermalStatusProvider = { powerSource.snapshot.value.thermalStatus },
                        experimentTracker = studioTracker,
                    )
                    val motionFilter = MotionFilter()
                    val motionSource = MotionSource(context = appContext, filter = motionFilter)
                    return StudioViewModel(
                        packageId = packageId,
                        initialPresetId = presetId,
                        packageStore = packageStore,
                        presetStore = presetStore,
                        settingsStore = settingsStore,
                        activeConfigStore = activeConfigStore,
                        previewRenderer = RenderThreadStudioRenderer(renderThread),
                        motionFilter = motionFilter,
                        motionController = AndroidStudioMotionController(motionSource),
                        powerObserver = AndroidStudioPowerObserver(powerSource),
                        isVitroActiveWallpaper = isVitroActiveWallpaper,
                        displayRotationProvider = {
                            val rotation = runCatching {
                                displayManager?.getDisplay(displayTracker.currentDisplayId())?.rotation
                                    ?: displayManager?.getDisplay(Display.DEFAULT_DISPLAY)?.rotation
                                    ?: 0
                            }.getOrDefault(0)
                            DisplayRotation.fromSurfaceRotation(rotation)
                        },
                        onDisplayIdChanged = { newDisplayId ->
                            displayTracker.updateDisplayId(newDisplayId)
                        },
                        experimentTracker = studioTracker,
                    ) as T
                }
            }
        }
    }
}

/**
 * Thread-safe active display ID holder shared between UI display migration callbacks and the
 * Studio render thread's refresh-rate and display-rotation queries.
 *
 * Supports an optional monotonically increasing generation so delayed callbacks from a prior
 * Activity/View generation can never overwrite a newer display ID, and triggers [onDisplayChanged]
 * only when the active display ID actually changes.
 */
internal class ActiveDisplayIdTracker(
    initialDisplayId: Int = Display.DEFAULT_DISPLAY,
    private val onDisplayChanged: () -> Unit = {},
) {
    private val lock = Any()

    @Volatile
    private var activeDisplayId: Int = initialDisplayId

    private var activeGeneration: Long = 0L

    fun currentDisplayId(): Int = activeDisplayId

    fun nextGeneration(): Long = synchronized(lock) { ++activeGeneration }

    fun updateDisplayId(newDisplayId: Int, generation: Long? = null): Boolean {
        val changed = synchronized(lock) {
            if (generation != null) {
                if (generation < activeGeneration) {
                    return false
                }
                if (generation > activeGeneration) {
                    activeGeneration = generation
                }
            }
            if (activeDisplayId == newDisplayId) {
                return false
            }
            activeDisplayId = newDisplayId
            true
        }
        if (changed) {
            onDisplayChanged()
        }
        return changed
    }
}
