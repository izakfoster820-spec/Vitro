package com.izakfoster.vitro

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.view.Surface
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.izakfoster.vitro.core.VitroPaths
import com.izakfoster.vitro.data.ActiveConfigStore
import com.izakfoster.vitro.data.PresetStore
import com.izakfoster.vitro.data.SettingsStore
import com.izakfoster.vitro.data.WallpaperState
import com.izakfoster.vitro.data.WallpaperStatus
import com.izakfoster.vitro.data.WallpaperStatusStore
import com.izakfoster.vitro.gl.FrameStats
import com.izakfoster.vitro.gl.HdrFormat
import com.izakfoster.vitro.gl.RenderConfig
import com.izakfoster.vitro.gl.RenderState
import com.izakfoster.vitro.gl.TierProfile
import com.izakfoster.vitro.pkg.PackageStore
import com.izakfoster.vitro.signals.LockState
import com.izakfoster.vitro.signals.MotionFilter
import com.izakfoster.vitro.signals.PowerSnapshot
import com.izakfoster.vitro.signals.UniformInputs
import com.izakfoster.vitro.ui.studio.StudioMotionController
import com.izakfoster.vitro.ui.studio.StudioPowerObserver
import com.izakfoster.vitro.ui.studio.StudioRenderer
import com.izakfoster.vitro.ui.studio.StudioScreen
import com.izakfoster.vitro.ui.studio.StudioViewModel
import com.izakfoster.vitro.ui.theme.ObsidianTheme
import com.izakfoster.vitro.wallpaper.WallpaperProcessSyncTestService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.float
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Strike 6 instrumented verification covering dynamic controls (including enum > 4 menu),
 * per-control reset & Reset all, zero disk I/O during edits, Save Preset enum-by-label JSON,
 * Set as Wallpaper cross-process `:wallpaper` sync when already active, Diagnostics HUD toggle,
 * and Simulate unlock transition.
 */
@RunWith(AndroidJUnit4::class)
class Strike6StudioInstrumentedTest {

    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var targetContext: Context
    private lateinit var sandboxRoot: File
    private lateinit var sandboxPaths: VitroPaths
    private lateinit var appPaths: VitroPaths

    @Before
    fun setUp() {
        targetContext = InstrumentationRegistry.getInstrumentation().targetContext
        sandboxRoot = File(targetContext.cacheDir, "s6_studio_${UUID.randomUUID()}").apply { mkdirs() }
        sandboxPaths = VitroPaths(
            filesDir = File(sandboxRoot, "files").apply { mkdirs() },
            cacheDir = File(sandboxRoot, "cache").apply { mkdirs() },
        )
        appPaths = VitroPaths(targetContext.filesDir, targetContext.cacheDir)
        clearDir(appPaths.stateDir)
        clearDir(appPaths.presetsDir)
    }

    @After
    fun tearDown() {
        clearDir(appPaths.stateDir)
        clearDir(appPaths.presetsDir)
        PackageStore(appPaths).deletePackage(TEST_PACKAGE_ID)
        sandboxRoot.deleteRecursively()
    }

    @Test
    fun dynamicControlsAndResetFromValidFullWithLargeEnum() {
        installValidFullWithLargeEnum(sandboxPaths)
        val viewModel = createStudioViewModel(sandboxPaths)

        composeRule.setContent {
            ObsidianTheme {
                StudioScreen(
                    viewModel = viewModel,
                    onBack = {},
                )
            }
        }
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            !viewModel.uiState.value.isLoading
        }

        // First parameter (float) is immediately active in Row 1 of the floating dock.
        composeRule.onNodeWithTag("param_slider_pDiskGlow").assertIsDisplayed()

        // Verify each parameter type and Engine control via the horizontal parameter chip strip.
        selectControlChip("pDiskTint")
        composeRule.onNodeWithTag("param_color_pDiskTint").assertIsDisplayed()

        selectControlChip("pLensing")
        composeRule.onNodeWithTag("param_bool_pLensing").assertIsDisplayed()

        selectControlChip("pStyle")
        composeRule.onNodeWithTag("param_enum_pStyle").assertIsDisplayed()

        selectControlChip("pPalette")
        composeRule.onNodeWithTag("param_enum_pPalette").assertIsDisplayed()

        // Select an option from the 5-option enum horizontal chip strip.
        composeRule.onNodeWithTag("param_enum_pPalette")
            .performScrollToNode(hasTestTag("param_enum_option_pPalette_Arctic"))
        composeRule.onNodeWithTag("param_enum_option_pPalette_Arctic").performClick()
        composeRule.runOnIdle {
            assertEquals("Arctic", viewModel.uiState.value.values["pPalette"]!!.jsonPrimitive.content)
        }

        // Verify automatic Engine group controls.
        selectControlChip("__engine_exposure__")
        composeRule.onNodeWithTag("engine_slider_exposure").assertIsDisplayed()

        selectControlChip("__engine_bloom_intensity__")
        composeRule.onNodeWithTag("engine_slider_bloom_intensity").assertIsDisplayed()

        selectControlChip("__engine_bloom_threshold__")
        composeRule.onNodeWithTag("engine_slider_bloom_threshold").assertIsDisplayed()

        // Toggle bool and edit float, verify per-control reset.
        selectControlChip("pLensing")
        composeRule.onNodeWithTag("param_bool_pLensing").performClick()
        composeRule.runOnIdle {
            assertFalse(viewModel.uiState.value.values["pLensing"]!!.jsonPrimitive.boolean)
            viewModel.onFloatParamChanged("pDiskGlow", 3.2f)
        }
        composeRule.onNodeWithTag("reset_Lensing").performClick()
        composeRule.runOnIdle {
            assertTrue(viewModel.uiState.value.values["pLensing"]!!.jsonPrimitive.boolean)
            assertEquals(3.2f, viewModel.uiState.value.values["pDiskGlow"]!!.jsonPrimitive.float, 1e-4f)
        }

        // Reset all restores defaults across manifest and Engine params.
        composeRule.onNodeWithTag("studio_reset_all").performClick()
        composeRule.runOnIdle {
            assertEquals(1.2f, viewModel.uiState.value.values["pDiskGlow"]!!.jsonPrimitive.float, 1e-4f)
            assertEquals("Obsidian", viewModel.uiState.value.values["pPalette"]!!.jsonPrimitive.content)
            assertEquals(1.1f, viewModel.uiState.value.exposure, 1e-4f)
        }
    }

    @Test
    fun editsProduceZeroDiskWritesAndSavePresetStoresEnumByLabel() {
        installValidFullWithLargeEnum(sandboxPaths)
        val presetStore = PresetStore(sandboxPaths)
        val viewModel = createStudioViewModel(sandboxPaths, presetStore = presetStore)

        composeRule.setContent {
            ObsidianTheme {
                StudioScreen(
                    viewModel = viewModel,
                    onBack = {},
                )
            }
        }
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            !viewModel.uiState.value.isLoading
        }

        // Edit multiple parameters including bool, enum <= 4, enum > 4, float, and Engine.
        selectControlChip("pLensing")
        composeRule.onNodeWithTag("param_bool_pLensing").performClick()

        selectControlChip("pStyle")
        composeRule.onNodeWithContentDescription("Style: Cold").performClick()

        selectControlChip("pPalette")
        composeRule.onNodeWithTag("param_enum_pPalette")
            .performScrollToNode(hasTestTag("param_enum_option_pPalette_Ember"))
        composeRule.onNodeWithTag("param_enum_option_pPalette_Ember").performClick()

        composeRule.runOnIdle {
            viewModel.onFloatParamChanged("pDiskGlow", 2.45f)
            viewModel.onExposureChanged(1.65f)
        }

        // Zero disk writes to state/ or presets/ during edits.
        assertFalse("state/ must not exist during edits", sandboxPaths.stateDir.exists())
        assertFalse("presets/ must not exist during edits", sandboxPaths.presetsDir.exists())

        // Save Preset through the real Studio UI dialog.
        composeRule.onNodeWithTag("studio_save_preset").performClick()
        composeRule.onNodeWithTag("save_preset_name_input").performTextInput("Night Drive")
        composeRule.onNodeWithTag("save_preset_confirm").performClick()

        composeRule.waitUntil(timeoutMillis = 5_000L) {
            presetStore.listAll().isNotEmpty()
        }
        val savedPresets = presetStore.listAll()
        assertEquals(1, savedPresets.size)
        val saved = savedPresets.first()
        assertEquals(1, saved.schema)
        assertEquals("Night Drive", saved.name)
        assertEquals(TEST_PACKAGE_ID, saved.packageId)
        assertEquals(2.45f, saved.uniformOverrides["pDiskGlow"]!!.jsonPrimitive.float, 1e-4f)
        assertFalse(saved.uniformOverrides["pLensing"]!!.jsonPrimitive.boolean)
        assertEquals("Cold", saved.uniformOverrides["pStyle"]!!.jsonPrimitive.content)
        assertEquals("Ember", saved.uniformOverrides["pPalette"]!!.jsonPrimitive.content)
        assertEquals(1.65f, saved.post.exposure ?: 0f, 1e-4f)
    }

    @Test
    fun setAsWallpaperWhenAlreadyActiveSyncsWallpaperProcessWithoutPicker() {
        installValidFullWithLargeEnum(appPaths)
        val activeStore = ActiveConfigStore.withBroadcast(targetContext, appPaths)
        val statusStore = WallpaperStatusStore(appPaths)
        val pickerLaunchCount = AtomicInteger(0)

        val connectedLatch = CountDownLatch(1)
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                connectedLatch.countDown()
            }
            override fun onServiceDisconnected(name: ComponentName?) = Unit
        }
        var bound = false
        try {
            val intent = Intent(targetContext, WallpaperProcessSyncTestService::class.java)
            bound = targetContext.bindService(intent, connection, Context.BIND_AUTO_CREATE)
            assertTrue("Failed to bind debug :wallpaper test service", bound)
            assertTrue("Timed out waiting for :wallpaper bind", connectedLatch.await(5, TimeUnit.SECONDS))

            val viewModel = createStudioViewModel(
                paths = appPaths,
                activeConfigStore = activeStore,
                isVitroActiveWallpaper = { true },
            )
            composeRule.setContent {
                ObsidianTheme {
                    StudioScreen(
                        viewModel = viewModel,
                        onBack = {},
                        onLaunchWallpaperPicker = { pickerLaunchCount.incrementAndGet() },
                    )
                }
            }
            composeRule.waitUntil(timeoutMillis = 5_000L) {
                !viewModel.uiState.value.isLoading
            }

            composeRule.runOnIdle {
                viewModel.onEnumParamChanged("pStyle", "Infrared")
            }
            composeRule.onNodeWithTag("studio_set_wallpaper").performClick()

            composeRule.waitUntil(timeoutMillis = 5_000L) {
                activeStore.read()?.packageId == TEST_PACKAGE_ID
            }
            val written = checkNotNull(activeStore.read())
            val applied = awaitStatus(statusStore, timeoutMs = 3_000L) { status ->
                status.appliedRevision == written.revision &&
                    status.state == WallpaperState.OK &&
                    status.packageId == TEST_PACKAGE_ID
            }
            assertNotNull(
                "Timed out waiting for :wallpaper rev=${written.revision}; last=${statusStore.read()}",
                applied,
            )
            assertEquals("Picker must NOT launch when Vitro is already active", 0, pickerLaunchCount.get())
        } finally {
            if (bound) {
                try {
                    targetContext.unbindService(connection)
                } catch (_: IllegalArgumentException) {
                    // Already unbound.
                }
            }
        }
    }

    @Test
    fun diagnosticsToggleShowsPreviewFpsAndSimulateUnlockTriggersTransition() {
        installValidFullWithLargeEnum(sandboxPaths)
        val viewModel = createStudioViewModel(sandboxPaths)

        composeRule.setContent {
            ObsidianTheme {
                StudioScreen(
                    viewModel = viewModel,
                    onBack = {},
                )
            }
        }
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            !viewModel.uiState.value.isLoading
        }

        // Hidden by default.
        assertTrue(composeRule.onAllNodesWithTag("diagnostics_overlay").fetchSemanticsNodes().isEmpty())

        // Toggle on -> explicitly shows "Preview FPS".
        composeRule.onNodeWithTag("studio_diagnostics_toggle").performClick()
        composeRule.onNodeWithTag("diagnostics_overlay").assertIsDisplayed()
        composeRule.onNodeWithText("Preview FPS").assertIsDisplayed()

        // Simulate unlock transitions LockSignal cleanly to Unlocking.
        assertEquals(LockState.Unlocked, viewModel.currentLockState())
        composeRule.onNodeWithTag("studio_simulate_unlock").performClick()
        composeRule.runOnIdle {
            assertEquals(LockState.Unlocking, viewModel.currentLockState())
        }

        // Eye button hides the HUD cleanly; tapping the canvas restores it.
        composeRule.onNodeWithTag("studio_hud_toggle").performClick()
        composeRule.waitUntil(timeoutMillis = 3_000L) {
            composeRule.onAllNodesWithTag("studio_bottom_dock").fetchSemanticsNodes().isEmpty()
        }
        composeRule.onNodeWithTag("studio_canvas_tap_target").performClick()
        composeRule.onNodeWithTag("studio_bottom_dock").assertIsDisplayed()
    }

    private fun selectControlChip(controlId: String) {
        val chipTag = "studio_param_chip_$controlId"
        composeRule.onNodeWithTag("studio_param_strip").performScrollToNode(hasTestTag(chipTag))
        composeRule.onNodeWithTag(chipTag).performClick()
    }

    private fun createStudioViewModel(
        paths: VitroPaths,
        presetStore: PresetStore = PresetStore(paths),
        activeConfigStore: ActiveConfigStore = ActiveConfigStore.withBroadcast(targetContext, paths),
        isVitroActiveWallpaper: () -> Boolean = { true },
    ): StudioViewModel {
        return StudioViewModel(
            packageId = TEST_PACKAGE_ID,
            initialPresetId = null,
            packageStore = PackageStore(paths),
            presetStore = presetStore,
            settingsStore = SettingsStore(paths),
            activeConfigStore = activeConfigStore,
            previewRenderer = FakePreviewRenderer(),
            motionFilter = MotionFilter(),
            motionController = NoopMotionController(),
            powerObserver = StaticPowerObserver(),
            isVitroActiveWallpaper = isVitroActiveWallpaper,
        )
    }

    private fun installValidFullWithLargeEnum(paths: VitroPaths) {
        val store = PackageStore(paths)
        val staging = paths.stagingDir("s6-${UUID.randomUUID()}").apply { mkdirs() }
        // Seed from valid_full's manifest.json schema/params and add a 5-option enum (pPalette).
        val assetManifest = readAssetText("vtr/valid_full/manifest.json")
        assertTrue(assetManifest.contains("\"pStyle\""))
        val cleanManifest = """{
  "schema": 1,
  "id": "$TEST_PACKAGE_ID",
  "name": "Valid Full Package",
  "version": "1.0.0",
  "author": "Vitro Tests",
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
      "options": ["Interstellar", "Cold", "Infrared"] },
    { "id": "pPalette", "type": "enum", "label": "Palette", "default": "Obsidian",
      "options": ["Obsidian", "Solar", "Arctic", "Ember", "Quartz"] }
  ],
  "presets": [
    { "name": "Gargantua", "values": { "pDiskGlow": 2.0, "pDiskTint": "#FFC890", "pLensing": true, "pStyle": "Interstellar" } }
  ]
}"""
        File(staging, "manifest.json").writeText(cleanManifest, Charsets.UTF_8)
        File(staging, "scene.frag").writeText(MINIMAL_FRAG, Charsets.UTF_8)
        store.installFromStaging(staging, id = TEST_PACKAGE_ID, replaceExisting = true)
    }

    private fun readAssetText(assetPath: String): String {
        val testContext = InstrumentationRegistry.getInstrumentation().context
        return testContext.assets.open(assetPath).bufferedReader(Charsets.UTF_8).use { it.readText() }
    }

    private fun awaitStatus(
        store: WallpaperStatusStore,
        timeoutMs: Long,
        predicate: (WallpaperStatus) -> Boolean,
    ): WallpaperStatus? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() <= deadline) {
            val current = store.read()
            if (current != null && predicate(current)) {
                return current
            }
            Thread.sleep(20L)
        }
        return null
    }

    private fun clearDir(dir: File) {
        if (dir.exists()) {
            dir.deleteRecursively()
        }
    }

    private class FakePreviewRenderer : StudioRenderer {
        private val _stats = MutableStateFlow(
            FrameStats(
                fps = 60f,
                frameMs = 8.4f,
                tier = TierProfile.BALANCED,
                hdrFormat = HdrFormat.RGBA16F,
                state = RenderState.OK,
                sceneWidth = 810,
                sceneHeight = 1800,
                glRenderer = "TestGL",
            ),
        )
        override val stats: StateFlow<FrameStats> = _stats
        override var inputSampler: ((Long) -> UniformInputs)? = null
        override fun attachSurface(surface: Surface, width: Int, height: Int) = Unit
        override fun resize(width: Int, height: Int) = Unit
        override fun setGate(open: Boolean) = Unit
        override fun applyConfig(config: RenderConfig) = Unit
        override fun detachSurfaceBlocking(timeoutMs: Long) = Unit
        override fun release() = Unit
    }

    private class NoopMotionController : StudioMotionController {
        override fun setActive(active: Boolean) = Unit
        override fun close() = Unit
    }

    private class StaticPowerObserver : StudioPowerObserver {
        private val _snapshot = MutableStateFlow(PowerSnapshot())
        override val snapshot: StateFlow<PowerSnapshot> = _snapshot
        override fun start() = Unit
        override fun close() = Unit
    }

    companion object {
        private const val TEST_PACKAGE_ID = "strike6-studio-test"
        private const val MINIMAL_FRAG = """#version 300 es
precision highp float;
in vec2 vUv;
out vec4 fragColor;
void main() { fragColor = vec4(vUv, 0.2, 1.0); }
"""
    }
}
