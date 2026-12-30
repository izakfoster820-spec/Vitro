package com.izakfoster.vitro.ui.studio

import android.view.Surface
import androidx.lifecycle.ViewModelStore
import com.izakfoster.vitro.core.Clock
import com.izakfoster.vitro.core.VitroPaths
import com.izakfoster.vitro.data.ActiveConfigStore
import com.izakfoster.vitro.data.PresetStore
import com.izakfoster.vitro.data.SettingsStore
import com.izakfoster.vitro.data.VitroSettings
import com.izakfoster.vitro.gl.FrameStats
import com.izakfoster.vitro.gl.RenderConfig
import com.izakfoster.vitro.gl.TierProfile
import com.izakfoster.vitro.pkg.PackageStore
import com.izakfoster.vitro.pkg.model.ParamValue
import com.izakfoster.vitro.pkg.model.PostOverrides
import com.izakfoster.vitro.signals.LockState
import com.izakfoster.vitro.signals.MotionFilter
import com.izakfoster.vitro.signals.PowerGovernor
import com.izakfoster.vitro.signals.PowerSnapshot
import com.izakfoster.vitro.signals.ThermalLevel
import com.izakfoster.vitro.signals.UniformInputs
import com.izakfoster.vitro.ui.studio.controls.HsvColor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.float
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
class StudioViewModelTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val testDispatcher = StandardTestDispatcher()
    private lateinit var paths: VitroPaths
    private lateinit var packageStore: PackageStore
    private lateinit var presetStore: PresetStore
    private lateinit var settingsStore: SettingsStore
    private lateinit var activeConfigStore: ActiveConfigStore
    private val reloadBroadcasts = mutableListOf<Long>()
    private val fakeClock = FakeClock()

    private lateinit var renderer: FakeStudioRenderer
    private lateinit var motion: FakeMotionController
    private lateinit var power: FakePowerObserver

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        val root = tempFolder.newFolder("studio_test")
        paths = VitroPaths(
            filesDir = File(root, "files").apply { mkdirs() },
            cacheDir = File(root, "cache").apply { mkdirs() },
        )
        reloadBroadcasts.clear()
        packageStore = PackageStore(paths, fakeClock)
        presetStore = PresetStore(paths, fakeClock)
        settingsStore = SettingsStore(paths)
        activeConfigStore = ActiveConfigStore(paths) { rev -> reloadBroadcasts.add(rev) }
        renderer = FakeStudioRenderer()
        motion = FakeMotionController()
        power = FakePowerObserver()
        installValidFullPackage()
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun installValidFullPackage(): String {
        val staging = paths.stagingDir("seed-valid-full").apply { mkdirs() }
        File(staging, "manifest.json").writeText(VALID_FULL_MANIFEST, Charsets.UTF_8)
        File(staging, "scene.frag").writeText(MINIMAL_FRAG, Charsets.UTF_8)
        packageStore.installFromStaging(staging, id = "valid-full", replaceExisting = true)
        return "valid-full"
    }

    private fun createViewModel(
        packageId: String = "valid-full",
        presetId: String? = null,
        isActiveWallpaper: () -> Boolean = { true },
        onDisplayIdChanged: (Int) -> Unit = {},
    ): StudioViewModel {
        return StudioViewModel(
            packageId = packageId,
            initialPresetId = presetId,
            packageStore = packageStore,
            presetStore = presetStore,
            settingsStore = settingsStore,
            activeConfigStore = activeConfigStore,
            previewRenderer = renderer,
            motionFilter = MotionFilter(),
            motionController = motion,
            powerObserver = power,
            isVitroActiveWallpaper = isActiveWallpaper,
            onDisplayIdChanged = onDisplayIdChanged,
            clock = fakeClock,
            ioDispatcher = testDispatcher,
        )
    }

    @Test
    fun initializesFromManifestDefaultsAndReusesLoadedPackageWithZeroDiskWritesDuringEdits() = runTest(testDispatcher) {
        val vm = createViewModel()
        advanceUntilIdle()

        val initial = vm.uiState.value
        assertFalse(initial.isLoading)
        assertEquals("valid-full", initial.manifest?.id)
        assertEquals(1, renderer.appliedConfigs.size)
        val initialPkg = checkNotNull(renderer.appliedConfigs.first().loadedPackage)

        assertFalse("state dir should be clean before edits", paths.stateDir.exists())
        assertFalse("presets dir should be clean before edits", paths.presetsDir.exists())

        // Perform float (quantized + clamped), color, bool, enum, and engine edits.
        vm.onFloatParamChanged("pDiskGlow", 2.346f)
        vm.onColorParamChanged("pDiskTint", "#a0c8ff")
        vm.onBoolParamChanged("pLensing", false)
        vm.onEnumParamChanged("pStyle", "Cold")
        vm.onExposureChanged(1.52f)
        vm.onBloomIntensityChanged(0.91f)
        vm.onBloomThresholdChanged(2.04f)
        advanceUntilIdle()

        val edited = vm.uiState.value
        assertEquals(2.35f, edited.values["pDiskGlow"]!!.jsonPrimitive.float, 1e-4f)
        assertEquals("#A0C8FF", edited.values["pDiskTint"]!!.jsonPrimitive.content)
        assertFalse(edited.values["pLensing"]!!.jsonPrimitive.boolean)
        assertEquals("Cold", edited.values["pStyle"]!!.jsonPrimitive.content)
        assertEquals(1.50f, edited.exposure, 1e-4f)
        assertEquals(0.90f, edited.bloomIntensity, 1e-4f)
        assertEquals(2.00f, edited.bloomThreshold, 1e-4f)

        // Exact same LoadedPackage reference reused (no shader recompile / texture reload).
        for (cfg in renderer.appliedConfigs) {
            assertSame(initialPkg, cfg.loadedPackage)
        }
        val latest = renderer.appliedConfigs.last()
        assertEquals(ParamValue.EnumValue(1), latest.paramValues["pStyle"])
        assertEquals(1.50f, latest.postOverride?.exposure ?: 0f, 1e-4f)

        // Zero disk writes to state/ or presets/ while editing.
        assertFalse("No writes to state/ during edits", paths.stateDir.exists())
        assertFalse("No writes to presets/ during edits", paths.presetsDir.exists())
    }

    @Test
    fun initializesFromExistingPresetAndSupportsBuiltInChipsAndResets() = runTest(testDispatcher) {
        val saved = presetStore.create(
            name = "Saved Arctic",
            packageId = "valid-full",
            uniformOverrides = mapOf(
                "pDiskGlow" to JsonPrimitive(3.1f),
                "pStyle" to JsonPrimitive("Infrared"),
            ),
            post = PostOverrides(exposure = 2.0f),
        )
        val vm = createViewModel(presetId = saved.id)
        advanceUntilIdle()

        assertEquals(saved.id, vm.uiState.value.sourcePresetId)
        assertEquals("Saved Arctic", vm.uiState.value.sourcePresetName)
        assertEquals(3.1f, vm.uiState.value.values["pDiskGlow"]!!.jsonPrimitive.float, 1e-4f)
        assertEquals("Infrared", vm.uiState.value.values["pStyle"]!!.jsonPrimitive.content)
        assertEquals(2.0f, vm.uiState.value.exposure, 1e-4f)

        vm.applyBuiltInPreset("Gargantua")
        assertEquals("Gargantua", vm.uiState.value.selectedBuiltInPresetName)
        assertEquals(2.0f, vm.uiState.value.values["pDiskGlow"]!!.jsonPrimitive.float, 1e-4f)
        assertEquals("#FFC890", vm.uiState.value.values["pDiskTint"]!!.jsonPrimitive.content)
        assertEquals("Interstellar", vm.uiState.value.values["pStyle"]!!.jsonPrimitive.content)
        assertEquals(1.1f, vm.uiState.value.exposure, 1e-4f)

        vm.onFloatParamChanged("pDiskGlow", 3.5f)
        assertNull(vm.uiState.value.selectedBuiltInPresetName)
        vm.resetParam("pDiskGlow")
        assertEquals(1.2f, vm.uiState.value.values["pDiskGlow"]!!.jsonPrimitive.float, 1e-4f)

        vm.onExposureChanged(3.0f)
        vm.resetAll()
        assertEquals(1.2f, vm.uiState.value.values["pDiskGlow"]!!.jsonPrimitive.float, 1e-4f)
        assertEquals("#FFB060", vm.uiState.value.values["pDiskTint"]!!.jsonPrimitive.content)
        assertTrue(vm.uiState.value.values["pLensing"]!!.jsonPrimitive.boolean)
        assertEquals("Interstellar", vm.uiState.value.values["pStyle"]!!.jsonPrimitive.content)
        assertEquals(1.1f, vm.uiState.value.exposure, 1e-4f)
    }

    @Test
    fun savePresetWritesSchema1JsonWithEnumStoredByLabel() = runTest(testDispatcher) {
        val vm = createViewModel()
        advanceUntilIdle()

        vm.onFloatParamChanged("pDiskGlow", 2.75f)
        vm.onBoolParamChanged("pLensing", false)
        vm.onEnumParamChanged("pStyle", "Infrared")
        vm.onExposureChanged(1.8f)

        vm.savePreset("Night drive")
        advanceUntilIdle()

        val presets = presetStore.listAll()
        assertEquals(1, presets.size)
        val saved = presets.first()
        assertEquals(1, saved.schema)
        assertEquals("Night drive", saved.name)
        assertEquals("valid-full", saved.packageId)
        assertEquals(2.75f, saved.uniformOverrides["pDiskGlow"]!!.jsonPrimitive.float, 1e-4f)
        assertFalse(saved.uniformOverrides["pLensing"]!!.jsonPrimitive.boolean)
        assertEquals("Infrared", saved.uniformOverrides["pStyle"]!!.jsonPrimitive.content)
        assertEquals(1.8f, saved.post.exposure ?: 0f, 1e-4f)
    }

    @Test
    fun setAsWallpaperActiveVsInactiveEmitsExpectedEventsAndReloadBroadcast() = runTest(testDispatcher) {
        val eventsActive = mutableListOf<StudioEvent>()
        val vmActive = createViewModel(isActiveWallpaper = { true })
        val job1 = launch { vmActive.events.collect(eventsActive::add) }
        advanceUntilIdle()

        vmActive.onEnumParamChanged("pStyle", "Cold")
        vmActive.setAsWallpaper()
        advanceUntilIdle()

        val writtenActive = checkNotNull(activeConfigStore.read())
        assertEquals("valid-full", writtenActive.packageId)
        assertEquals("Cold", writtenActive.values["pStyle"]!!.jsonPrimitive.content)
        assertEquals(listOf(writtenActive.revision), reloadBroadcasts)
        assertEquals(1, eventsActive.size)
        assertTrue(eventsActive.first() is StudioEvent.WallpaperAppliedInPlace)
        assertEquals("Live wallpaper updated.", vmActive.uiState.value.statusBanner?.message)
        job1.cancel()

        val eventsInactive = mutableListOf<StudioEvent>()
        val vmInactive = createViewModel(isActiveWallpaper = { false })
        val job2 = launch { vmInactive.events.collect(eventsInactive::add) }
        advanceUntilIdle()

        vmInactive.setAsWallpaper()
        advanceUntilIdle()
        assertEquals(2, reloadBroadcasts.size)
        assertTrue(eventsInactive.contains(StudioEvent.LaunchWallpaperPicker))
        job2.cancel()
    }

    @Test
    fun powerGovernorMatchesEffectiveTierAndMotionGatingFollowsLifecycleAndSensitivity() = runTest(testDispatcher) {
        settingsStore.write(
            VitroSettings(
                tier = TierProfile.ULTRA,
                autoBattery = true,
                gyroSensitivity = 0f,
                launcherScroll = true,
            ),
            notify = false,
        )
        val vm = createViewModel()
        advanceUntilIdle()

        assertEquals(TierProfile.ULTRA, vm.uiState.value.effectiveTier)
        vm.onResumeChanged(true)
        assertTrue(renderer.gateHistory.last())
        assertFalse("gyroSensitivity=0 must keep MotionSource inactive", motion.activeHistory.last())

        // Thermal severe caps ULTRA -> BATTERY with reason.
        power.emit(PowerSnapshot(batteryPercent = 80, thermalLevel = ThermalLevel.SEVERE))
        advanceUntilIdle()
        assertEquals(TierProfile.BATTERY, vm.uiState.value.effectiveTier)
        assertEquals(PowerGovernor.REASON_THERMAL, vm.uiState.value.governorReason)
        assertEquals(TierProfile.BATTERY, renderer.appliedConfigs.last().effectiveTier)

        // Simulate unlock transitions LockSignal and feeds pinned scroll = 0.5f.
        assertEquals(LockState.Unlocked, vm.currentLockState())
        vm.simulateUnlock()
        assertEquals(LockState.Unlocking, vm.currentLockState())
        val sampler = checkNotNull(renderer.inputSampler)
        val sampleStart = sampler.invoke(fakeClock.nowNanos)
        assertEquals(0.5f, sampleStart.scroll, 1e-5f)
        assertEquals(0f, sampleStart.lockState, 1e-4f)

        fakeClock.advanceMs(300L)
        val samplePeak = sampler.invoke(fakeClock.nowNanos)
        assertTrue("Expected positive unlockPulse at 300ms", samplePeak.unlockPulse > 0.9f)

        vm.onResumeChanged(false)
        assertFalse(renderer.gateHistory.last())

        // Clearing ViewModelStore triggers onCleared -> releases renderer, motion, and power.
        val store = ViewModelStore()
        store.put("studio", vm)
        store.clear()
        assertTrue(renderer.released)
        assertTrue(motion.closed)
        assertTrue(power.closed)
        assertNull(renderer.inputSampler)
    }

    @Test
    fun hsvColorRoundTripAndHexValidation() {
        assertTrue(HsvColor.isValidHex("#FFB060"))
        assertTrue(HsvColor.isValidHex("#a0c8ff"))
        assertFalse(HsvColor.isValidHex("#FFF"))
        assertFalse(HsvColor.isValidHex("FFB060"))
        assertFalse(HsvColor.isValidHex("#GGGGGG"))

        val samples = listOf("#FF0000", "#00FF00", "#0000FF", "#FFB060", "#A0C8FF", "#121216", "#FFFFFF", "#000000")
        for (hex in samples) {
            val hsv = HsvColor.hexToHsv(hex)
            val roundTripped = HsvColor.hsvToHex(hsv.hue, hsv.saturation, hsv.value)
            assertEquals("Round-trip mismatch for $hex", hex, roundTripped)
        }
    }

    @Test
    fun simulateWakeResetsScreenOnTimeAndPhysicsStaysBounded() = runTest(testDispatcher) {
        val vm = createViewModel()
        advanceUntilIdle()
        vm.onResumeChanged(true)

        val sampler = checkNotNull(renderer.inputSampler)
        val t0 = sampler.invoke(fakeClock.nowNanos)
        assertEquals(0f, t0.screenOnTime, 1e-5f)
        assertTrue(t0.physicsX in -1f..1f && t0.physicsY in -1f..1f)

        fakeClock.advanceMs(3_200L)
        val t1 = sampler.invoke(fakeClock.nowNanos)
        assertEquals(3.2f, t1.screenOnTime, 1e-4f)

        vm.simulateWake()
        assertTrue(vm.uiState.value.isWakeSimulating)
        val tReset = sampler.invoke(fakeClock.nowNanos)
        assertEquals(0f, tReset.screenOnTime, 1e-5f)

        fakeClock.advanceMs(500L)
        val tAfter = sampler.invoke(fakeClock.nowNanos)
        assertEquals(0.5f, tAfter.screenOnTime, 1e-4f)
        assertTrue(tAfter.physicsX in -1f..1f && tAfter.physicsY in -1f..1f)

        advanceUntilIdle()
        assertFalse(vm.uiState.value.isWakeSimulating)
    }

    @Test
    fun userPresetsAreLoadedAndAppliedInMemoryAndDockItemsOrderGroupsCorrectly() = runTest(testDispatcher) {
        val savedA = presetStore.create(
            name = "Warm Horizon",
            packageId = "valid-full",
            uniformOverrides = mapOf(
                "pDiskGlow" to JsonPrimitive(3.4f),
                "pStyle" to JsonPrimitive("Cold"),
            ),
            post = PostOverrides(exposure = 1.75f),
        )
        val vm = createViewModel()
        advanceUntilIdle()

        assertEquals(listOf(savedA.id), vm.uiState.value.userPresets.map { it.id })
        assertNull(vm.uiState.value.selectedUserPresetId)

        val manifest = checkNotNull(vm.uiState.value.manifest)
        val dockItems = com.izakfoster.vitro.ui.studio.controls.buildStudioControlItems(manifest)
        assertEquals(
            listOf(
                com.izakfoster.vitro.ui.studio.controls.StudioControlItem.PRESETS_ID,
                "pDiskGlow",
                "pDiskTint",
                "pLensing",
                "pStyle",
                com.izakfoster.vitro.ui.studio.controls.StudioControlItem.ENGINE_EXPOSURE_ID,
                com.izakfoster.vitro.ui.studio.controls.StudioControlItem.ENGINE_BLOOM_INTENSITY_ID,
                com.izakfoster.vitro.ui.studio.controls.StudioControlItem.ENGINE_BLOOM_THRESHOLD_ID,
            ),
            dockItems.map { it.id },
        )

        vm.applyUserPreset(savedA.id)
        assertEquals(savedA.id, vm.uiState.value.selectedUserPresetId)
        assertEquals("Warm Horizon", vm.uiState.value.sourcePresetName)
        assertEquals(3.4f, vm.uiState.value.values["pDiskGlow"]!!.jsonPrimitive.float, 1e-4f)
        assertEquals("Cold", vm.uiState.value.values["pStyle"]!!.jsonPrimitive.content)
        assertEquals(1.75f, vm.uiState.value.exposure, 1e-4f)

        val glowItem = dockItems.first { it.id == "pDiskGlow" }
        val exposureItem = dockItems.first { it.id == com.izakfoster.vitro.ui.studio.controls.StudioControlItem.ENGINE_EXPOSURE_ID }
        assertTrue(com.izakfoster.vitro.ui.studio.controls.isStudioControlModified(glowItem, manifest, vm.uiState.value))
        assertTrue(com.izakfoster.vitro.ui.studio.controls.isStudioControlModified(exposureItem, manifest, vm.uiState.value))

        vm.savePreset("Warm Horizon 2")
        advanceUntilIdle()
        assertEquals(2, vm.uiState.value.userPresets.size)
        assertEquals("Warm Horizon 2", vm.uiState.value.userPresets.first().name)
        assertEquals(vm.uiState.value.userPresets.first().id, vm.uiState.value.selectedUserPresetId)
    }

    @Test
    fun onDisplayChangedDelegatesToDisplayIdCallback() = runTest(testDispatcher) {
        val observedDisplayIds = mutableListOf<Int>()
        val vm = createViewModel(onDisplayIdChanged = observedDisplayIds::add)
        advanceUntilIdle()

        vm.onDisplayChanged(0)
        vm.onDisplayChanged(2)
        assertEquals(listOf(0, 2), observedDisplayIds)
    }

    @Test
    fun staleDisplaySyncSinkIsIgnoredAfterNewerViewRegisters() = runTest(testDispatcher) {
        val observedDisplayIds = mutableListOf<Int>()
        val vm = createViewModel(onDisplayIdChanged = observedDisplayIds::add)
        advanceUntilIdle()

        val oldSink = vm.registerDisplaySyncSink()
        oldSink(0)

        val newSink = vm.registerDisplaySyncSink()
        newSink(2)

        // Delayed callback from the superseded View generation must be ignored.
        oldSink(0)
        newSink(3)

        assertEquals(listOf(0, 2, 3), observedDisplayIds)
    }

    @Test
    fun sameTierGovernorReasonChangesPushMatchingRenderConfig() = runTest(testDispatcher) {
        settingsStore.write(
            VitroSettings(
                tier = TierProfile.BATTERY,
                autoBattery = true,
                gyroSensitivity = 0f,
                launcherScroll = true,
            ),
            notify = false,
        )
        val vm = createViewModel()
        advanceUntilIdle()

        assertEquals(TierProfile.BATTERY, vm.uiState.value.effectiveTier)
        assertNull(vm.uiState.value.governorReason)
        assertEquals(TierProfile.BATTERY, renderer.appliedConfigs.last().effectiveTier)
        assertNull(renderer.appliedConfigs.last().governorReason)

        // Manual BATTERY -> thermal-clamped BATTERY (tier unchanged, reason null -> "Thermal").
        power.emit(PowerSnapshot(batteryPercent = 80, thermalLevel = ThermalLevel.SEVERE))
        advanceUntilIdle()
        assertEquals(TierProfile.BATTERY, vm.uiState.value.effectiveTier)
        assertEquals(PowerGovernor.REASON_THERMAL, vm.uiState.value.governorReason)
        assertEquals(TierProfile.BATTERY, renderer.appliedConfigs.last().effectiveTier)
        assertEquals(PowerGovernor.REASON_THERMAL, renderer.appliedConfigs.last().governorReason)

        // Thermal -> Power saver while remaining on BATTERY.
        power.emit(PowerSnapshot(batteryPercent = 80, isPowerSaveMode = true, thermalLevel = ThermalLevel.NONE))
        advanceUntilIdle()
        assertEquals(TierProfile.BATTERY, vm.uiState.value.effectiveTier)
        assertEquals(PowerGovernor.REASON_POWER_SAVER, vm.uiState.value.governorReason)
        assertEquals(PowerGovernor.REASON_POWER_SAVER, renderer.appliedConfigs.last().governorReason)

        // Clear governor reason back to null while remaining on BATTERY.
        power.emit(PowerSnapshot(batteryPercent = 80, isPowerSaveMode = false, thermalLevel = ThermalLevel.NONE))
        advanceUntilIdle()
        assertEquals(TierProfile.BATTERY, vm.uiState.value.effectiveTier)
        assertNull(vm.uiState.value.governorReason)
        assertNull(renderer.appliedConfigs.last().governorReason)
    }

    private class FakeClock(var nowNanos: Long = 1_000_000_000L) : Clock {
        var wallMs: Long = 1_766_357_100_000L
        override fun monotonicNanos(): Long = nowNanos
        override fun currentTimeMillis(): Long = wallMs
        fun advanceMs(ms: Long) {
            nowNanos += ms * 1_000_000L
            wallMs += ms
        }
    }

    private class FakeStudioRenderer : StudioRenderer {
        private val _stats = MutableStateFlow(FrameStats())
        override val stats: StateFlow<FrameStats> = _stats
        override var inputSampler: ((Long) -> UniformInputs)? = null
        val appliedConfigs = mutableListOf<RenderConfig>()
        val gateHistory = mutableListOf<Boolean>()
        var released: Boolean = false

        override fun attachSurface(surface: Surface, width: Int, height: Int) = Unit
        override fun resize(width: Int, height: Int) = Unit
        override fun setGate(open: Boolean) {
            gateHistory.add(open)
        }
        override fun applyConfig(config: RenderConfig) {
            appliedConfigs.add(config)
        }
        override fun detachSurfaceBlocking(timeoutMs: Long) = Unit
        override fun release() {
            released = true
        }
    }

    private class FakeMotionController : StudioMotionController {
        val activeHistory = mutableListOf<Boolean>()
        var closed: Boolean = false
        override fun setActive(active: Boolean) {
            activeHistory.add(active)
        }
        override fun close() {
            closed = true
        }
    }

    private class FakePowerObserver : StudioPowerObserver {
        private val _snapshot = MutableStateFlow(PowerSnapshot())
        override val snapshot: StateFlow<PowerSnapshot> = _snapshot
        var closed: Boolean = false
        override fun start() = Unit
        fun emit(next: PowerSnapshot) {
            _snapshot.value = next
        }
        override fun close() {
            closed = true
        }
    }

    companion object {
        private const val MINIMAL_FRAG = """#version 300 es
precision highp float;
in vec2 vUv;
out vec4 fragColor;
void main() { fragColor = vec4(vUv, 0.2, 1.0); }
"""

        private const val VALID_FULL_MANIFEST = """{
  "schema": 1,
  "id": "valid-full",
  "name": "Valid Full Package",
  "version": "1.0.0",
  "post": {
    "exposure": 1.1,
    "tonemap": "aces",
    "bloom": { "enabled": true, "threshold": 1.0, "knee": 0.5, "intensity": 0.6, "radius": 0.85 }
  },
  "params": [
    { "id": "pDiskGlow", "type": "float", "label": "Disk glow", "group": "Accretion",
      "default": 1.2, "min": 0.0, "max": 4.0, "step": 0.01 },
    { "id": "pDiskTint", "type": "color", "label": "Disk tint", "group": "Accretion", "default": "#FFB060" },
    { "id": "pLensing", "type": "bool", "label": "Lensing", "default": true },
    { "id": "pStyle", "type": "enum", "label": "Style", "default": "Interstellar",
      "options": ["Interstellar", "Cold", "Infrared"] }
  ],
  "presets": [
    { "name": "Gargantua", "values": { "pDiskGlow": 2.0, "pDiskTint": "#FFC890", "pLensing": true, "pStyle": "Interstellar" } }
  ]
}"""
    }
}
