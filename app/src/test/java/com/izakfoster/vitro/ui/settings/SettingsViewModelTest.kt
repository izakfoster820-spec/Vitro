package com.izakfoster.vitro.ui.settings

import com.izakfoster.vitro.core.VitroPaths
import com.izakfoster.vitro.data.ActiveConfig
import com.izakfoster.vitro.data.ActiveConfigStore
import com.izakfoster.vitro.data.SettingsStore
import com.izakfoster.vitro.data.WallpaperStatus
import com.izakfoster.vitro.data.WallpaperStatusStore
import com.izakfoster.vitro.gl.TierProfile
import com.izakfoster.vitro.pkg.PackageImporter
import com.izakfoster.vitro.pkg.PackageStore
import com.izakfoster.vitro.pkg.ShaderValidationOutcome
import com.izakfoster.vitro.pkg.ShaderValidator
import com.izakfoster.vitro.signals.PowerGovernor
import com.izakfoster.vitro.signals.PowerSnapshot
import com.izakfoster.vitro.signals.ThermalLevel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@OptIn(ExperimentalCoroutinesApi::class)
class SettingsViewModelTest {

    private val testDispatcher = StandardTestDispatcher()
    private lateinit var tempRoot: File
    private lateinit var paths: VitroPaths
    private lateinit var packageStore: PackageStore
    private lateinit var wallpaperStatusStore: WallpaperStatusStore
    private val settingsBroadcasts = ArrayList<Long>()
    private val activeBroadcasts = ArrayList<Long>()
    private lateinit var settingsStore: SettingsStore
    private lateinit var activeConfigStore: ActiveConfigStore

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        tempRoot = Files.createTempDirectory("vitro_settings_vm_test").toFile()
        paths = VitroPaths(
            filesDir = File(tempRoot, "files").apply { mkdirs() },
            cacheDir = File(tempRoot, "cache").apply { mkdirs() },
        )
        packageStore = PackageStore(paths)
        wallpaperStatusStore = WallpaperStatusStore(paths)
        settingsBroadcasts.clear()
        activeBroadcasts.clear()
        settingsStore = SettingsStore(paths) { rev -> settingsBroadcasts.add(rev) }
        activeConfigStore = ActiveConfigStore(paths) { rev -> activeBroadcasts.add(rev) }
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        tempRoot.deleteRecursively()
    }

    @Test
    fun settingChangesWriteAtomicallyAndEmitReloadBroadcasts() = runTest(testDispatcher) {
        wallpaperStatusStore.write(
            WallpaperStatus(hdrFormat = "RGBA16F", glRenderer = "Mali-G715"),
            notify = false,
        )
        val vm = createViewModel()
        advanceUntilIdle()

        assertEquals("Mali-G715", vm.uiState.value.glRenderer)
        assertEquals("RGBA16F", vm.uiState.value.hdrFormat)

        vm.setTier(TierProfile.ULTRA)
        advanceUntilIdle()
        assertEquals(TierProfile.ULTRA, settingsStore.read().tier)
        assertEquals(1, settingsBroadcasts.size)

        vm.setAutoBattery(false)
        advanceUntilIdle()
        assertEquals(false, settingsStore.read().autoBattery)
        assertEquals(2, settingsBroadcasts.size)

        vm.setLauncherScroll(false)
        advanceUntilIdle()
        assertEquals(false, settingsStore.read().launcherScroll)
        assertEquals(3, settingsBroadcasts.size)

        vm.setGyroSensitivity(1.75f, immediate = false)
        advanceTimeBy(150L)
        advanceUntilIdle()
        assertEquals(1.75f, settingsStore.read().gyroSensitivity, 0.001f)
        assertEquals(4, settingsBroadcasts.size)

        vm.setGyroSensitivity(2.8f, immediate = true)
        advanceUntilIdle()
        assertEquals(2.0f, settingsStore.read().gyroSensitivity, 0.001f)
        assertEquals(5, settingsBroadcasts.size)
        assertTrue(paths.settingsFile.isFile)
    }

    @Test
    fun powerGovernorReasonUpdatesWhenBatteryLowOrThermal() = runTest(testDispatcher) {
        val vm = createViewModel()
        advanceUntilIdle()

        vm.setTier(TierProfile.ULTRA)
        advanceUntilIdle()

        vm.updatePowerSnapshot(
            PowerSnapshot(
                batteryPercent = 18,
                isCharging = false,
                isPowerSaveMode = false,
                thermalLevel = ThermalLevel.NONE,
            ),
        )
        assertEquals(TierProfile.BATTERY, vm.uiState.value.powerDecision.effectiveTier)
        assertEquals("Auto: battery 18%", vm.uiState.value.powerDecision.reason)

        vm.updatePowerSnapshot(
            PowerSnapshot(
                batteryPercent = 80,
                isCharging = true,
                isPowerSaveMode = false,
                thermalLevel = ThermalLevel.MODERATE,
            ),
        )
        assertEquals(TierProfile.ULTRA, vm.uiState.value.powerDecision.effectiveTier)
        assertNull(vm.uiState.value.powerDecision.reason)

        vm.updatePowerSnapshot(
            PowerSnapshot(
                batteryPercent = 80,
                isCharging = true,
                isPowerSaveMode = false,
                thermalLevel = ThermalLevel.SEVERE,
            ),
        )
        assertEquals(TierProfile.BATTERY, vm.uiState.value.powerDecision.effectiveTier)
        assertEquals(PowerGovernor.REASON_THERMAL, vm.uiState.value.powerDecision.reason)

        vm.setAutoBattery(false)
        advanceUntilIdle()
        vm.updatePowerSnapshot(
            PowerSnapshot(
                batteryPercent = 15,
                isCharging = false,
                isPowerSaveMode = true,
                thermalLevel = ThermalLevel.NONE,
            ),
        )
        assertEquals(TierProfile.ULTRA, vm.uiState.value.powerDecision.effectiveTier)
        assertNull(vm.uiState.value.powerDecision.reason)
    }

    @Test
    fun deletingActivePackageFromSettingsClearsActiveConfig() = runTest(testDispatcher) {
        val importer = PackageImporter(
            paths = paths,
            store = packageStore,
            shaderValidator = ShaderValidator { _, _, _ -> ShaderValidationOutcome.Valid(emptyList(), 4.0, false) },
        )
        val vtr = writeTestVtr("nebula.vtr", id = "nebula.one", name = "Nebula")
        importer.importArchive(vtr)
        activeConfigStore.write(ActiveConfig(packageId = "nebula.one"), notify = false)
        activeBroadcasts.clear()

        val vm = createViewModel()
        advanceUntilIdle()

        val pkg = vm.uiState.value.packages.single()
        assertNotNull(pkg)
        assertTrue(vm.uiState.value.totalStorageBytes > 0L)

        vm.requestDeletePackage(pkg)
        vm.confirmDeletePackage()
        advanceUntilIdle()

        assertTrue(vm.uiState.value.packages.isEmpty())
        assertEquals(0L, vm.uiState.value.totalStorageBytes)
        assertNull(activeConfigStore.read()?.packageId)
        assertEquals(1, activeBroadcasts.size)
    }

    private fun createViewModel(): SettingsViewModel = SettingsViewModel(
        settingsStore = settingsStore,
        packageStore = packageStore,
        activeConfigStore = activeConfigStore,
        wallpaperStatusStore = wallpaperStatusStore,
        powerGovernor = PowerGovernor(),
        glRendererProvider = { "FallbackGL" },
        ioDispatcher = testDispatcher,
    )

    private fun writeTestVtr(fileName: String, id: String, name: String): File {
        val target = File(paths.importCacheDir, fileName)
        target.parentFile?.mkdirs()
        val manifest = """{"schema":1,"id":"$id","name":"$name","version":"1.0.0"}"""
        val frag = "#version 300 es\nprecision highp float;\nout vec4 fragColor;\nvoid main(){fragColor=vec4(1.0);}\n"
        ZipOutputStream(FileOutputStream(target)).use { zos ->
            zos.putNextEntry(ZipEntry("manifest.json"))
            zos.write(manifest.toByteArray(Charsets.UTF_8))
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("scene.frag"))
            zos.write(frag.toByteArray(Charsets.UTF_8))
            zos.closeEntry()
        }
        return target
    }
}
