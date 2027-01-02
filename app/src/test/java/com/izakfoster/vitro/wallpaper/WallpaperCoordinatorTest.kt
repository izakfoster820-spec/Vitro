package com.izakfoster.vitro.wallpaper

import com.izakfoster.vitro.core.Clock
import com.izakfoster.vitro.core.VitroPaths
import com.izakfoster.vitro.data.ActiveConfig
import com.izakfoster.vitro.data.ActiveConfigStore
import com.izakfoster.vitro.data.ConfigReloadEvent
import com.izakfoster.vitro.data.SettingsStore
import com.izakfoster.vitro.data.VitroSettings
import com.izakfoster.vitro.data.WallpaperState
import com.izakfoster.vitro.data.WallpaperStatus
import com.izakfoster.vitro.data.WallpaperStatusStore
import com.izakfoster.vitro.gl.FrameStats
import com.izakfoster.vitro.gl.HdrFormat
import com.izakfoster.vitro.gl.RenderState
import com.izakfoster.vitro.gl.TierProfile
import com.izakfoster.vitro.pkg.PackageStore
import com.izakfoster.vitro.signals.PowerSnapshot
import com.izakfoster.vitro.signals.ThermalLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.UUID

class WallpaperCoordinatorTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class FakeClock(var nowMs: Long = 10_000L) : Clock {
        override fun monotonicNanos(): Long = nowMs * 1_000_000L
        override fun currentTimeMillis(): Long = nowMs
    }

    private class Harness(
        val paths: VitroPaths,
        val clock: FakeClock,
        val packageStore: PackageStore,
        val activeConfigStore: ActiveConfigStore,
        val settingsStore: SettingsStore,
        val statusStore: WallpaperStatusStore,
        val crashSentinel: CrashSentinel,
    )

    private fun newHarness(): Harness {
        val paths = VitroPaths(tempFolder.newFolder(), tempFolder.newFolder())
        val clock = FakeClock()
        return Harness(
            paths = paths,
            clock = clock,
            packageStore = PackageStore(paths, clock = clock),
            activeConfigStore = ActiveConfigStore(paths),
            settingsStore = SettingsStore(paths),
            statusStore = WallpaperStatusStore(paths = paths, clock = clock),
            crashSentinel = CrashSentinel(paths, clock = clock),
        )
    }

    private fun installMinimalPackage(store: PackageStore, id: String, frag: String = VALID_FRAG): DiskPackageSnapshot {
        val staging = store.paths.stagingDir(UUID.randomUUID().toString())
        staging.mkdirs()
        File(staging, "manifest.json").writeText(
            """{"schema":1,"id":"$id","name":"Pkg $id","version":"1.0.0"}""",
            Charsets.UTF_8,
        )
        File(staging, "scene.frag").writeText(frag, Charsets.UTF_8)
        store.installFromStaging(staging, id = id, replaceExisting = true)
        return checkNotNull(PackageStoreSnapshotLoader(store).load(id))
    }

    @Test
    fun startupWithSentinelSkipsPackageAndWritesSafeMode() {
        val h = newHarness()
        val snapshot = installMinimalPackage(h.packageStore, "crashed-pkg")
        val active = h.activeConfigStore.write(ActiveConfig(packageId = "crashed-pkg"), notify = false)
        h.crashSentinel.write("crashed-pkg", active.revision)

        var loadCalls = 0
        val coordinator = WallpaperCoordinator(
            activeConfigStore = h.activeConfigStore,
            settingsStore = h.settingsStore,
            statusStore = h.statusStore,
            crashSentinel = h.crashSentinel,
            packageLoader = {
                loadCalls++
                snapshot
            },
        )

        val target = coordinator.initialize()
        assertNull(target.loadedPackage)
        assertEquals(WallpaperStatus.REASON_CRASHED_ON_LOAD, target.safeModeReason)
        assertEquals(0, loadCalls)

        val status = h.statusStore.read()
        assertNotNull(status)
        assertEquals(WallpaperState.SAFE_MODE, status?.state)
        assertEquals(WallpaperStatus.REASON_CRASHED_ON_LOAD, status?.reason)
        assertEquals("crashed-pkg", status?.packageId)
        assertEquals(active.revision, status?.appliedRevision)
        assertNotNull(h.crashSentinel.checkForCrash())

        // Settings-only reload keeps crashed package quarantined in Safe mode.
        val settingsTarget = coordinator.onConfigReload(
            ConfigReloadEvent(
                active = active,
                settings = VitroSettings(revision = 2L, tier = TierProfile.ULTRA),
                activeChanged = false,
                settingsChanged = true,
            ),
        )
        assertNull(settingsTarget.loadedPackage)
        assertEquals(TierProfile.ULTRA, settingsTarget.baseTier)
        assertEquals(0, loadCalls)
    }

    @Test
    fun activeChangeReloadClearsStartupQuarantineAndLoadsPackage() {
        val h = newHarness()
        val snapshot = installMinimalPackage(h.packageStore, "recover-pkg")
        val initialActive = h.activeConfigStore.write(ActiveConfig(packageId = "recover-pkg"), notify = false)
        h.crashSentinel.write("recover-pkg", initialActive.revision)

        val coordinator = WallpaperCoordinator(
            activeConfigStore = h.activeConfigStore,
            settingsStore = h.settingsStore,
            statusStore = h.statusStore,
            crashSentinel = h.crashSentinel,
            packageLoader = PackageStoreSnapshotLoader(h.packageStore),
        )

        assertNull(coordinator.initialize().loadedPackage)

        val reloaded = h.activeConfigStore.write(ActiveConfig(packageId = "recover-pkg"), notify = false)
        val target = coordinator.onConfigReload(
            ConfigReloadEvent(
                active = reloaded,
                settings = VitroSettings.DEFAULT,
                activeChanged = true,
                settingsChanged = false,
            ),
        )
        assertEquals(snapshot.loaded, target.loadedPackage)
        assertNull(target.safeModeReason)
        assertEquals(reloaded.revision, h.crashSentinel.checkForCrash()?.revision)
    }

    @Test
    fun missingPackageRetriesOnceAndFallsBackToSafeMode() {
        val h = newHarness()
        val active = h.activeConfigStore.write(ActiveConfig(packageId = "missing-pkg"), notify = false)
        val sleepDelays = mutableListOf<Long>()
        var attempts = 0

        val coordinator = WallpaperCoordinator(
            activeConfigStore = h.activeConfigStore,
            settingsStore = h.settingsStore,
            statusStore = h.statusStore,
            crashSentinel = h.crashSentinel,
            packageLoader = {
                attempts++
                null
            },
            sleeper = { sleepDelays.add(it) },
        )

        val target = coordinator.initialize()
        assertEquals(2, attempts)
        assertEquals(listOf(WallpaperCoordinator.REPLACE_RETRY_DELAY_MS), sleepDelays)
        assertNull(target.loadedPackage)
        assertEquals(WallpaperStatus.REASON_PACKAGE_MISSING, target.safeModeReason)

        val status = h.statusStore.read()
        assertEquals(WallpaperState.SAFE_MODE, status?.state)
        assertEquals(WallpaperStatus.REASON_PACKAGE_MISSING, status?.reason)
        assertEquals("missing-pkg", status?.packageId)
        assertEquals(active.revision, status?.appliedRevision)
    }

    @Test
    fun replaceReadRetrySucceedsAfterSingle200MsDelay() {
        val h = newHarness()
        val snapshot = installMinimalPackage(h.packageStore, "replace-pkg")
        h.activeConfigStore.write(ActiveConfig(packageId = "replace-pkg"), notify = false)
        val sleepDelays = mutableListOf<Long>()
        var attempts = 0

        val coordinator = WallpaperCoordinator(
            activeConfigStore = h.activeConfigStore,
            settingsStore = h.settingsStore,
            statusStore = h.statusStore,
            crashSentinel = h.crashSentinel,
            packageLoader = {
                attempts++
                if (attempts == 1) null else snapshot
            },
            sleeper = { sleepDelays.add(it) },
        )

        val target = coordinator.initialize()
        assertEquals(2, attempts)
        assertEquals(listOf(200L), sleepDelays)
        assertEquals(snapshot.loaded, target.loadedPackage)
        assertNull(target.safeModeReason)
        assertEquals("replace-pkg", h.crashSentinel.checkForCrash()?.packageId)
    }

    @Test
    fun compileErrorClearsSentinelAndWritesErrorStatus() {
        val h = newHarness()
        installMinimalPackage(h.packageStore, "pkg-good")
        installMinimalPackage(h.packageStore, "pkg-broken")
        h.activeConfigStore.write(ActiveConfig(packageId = "pkg-good"), notify = false)

        val coordinator = WallpaperCoordinator(
            activeConfigStore = h.activeConfigStore,
            settingsStore = h.settingsStore,
            statusStore = h.statusStore,
            crashSentinel = h.crashSentinel,
            packageLoader = PackageStoreSnapshotLoader(h.packageStore),
        )

        val firstTarget = coordinator.initialize()
        coordinator.onEngineFrameStats(
            FrameStats(
                hdrFormat = HdrFormat.RGBA16F,
                state = RenderState.OK,
                glRenderer = "TestGPU",
                framesRendered = 1L,
                appliedConfigRevision = firstTarget.dispatchSeq,
                activePackageId = "pkg-good",
            ),
            isAuthoritative = true,
        )
        assertEquals(WallpaperState.OK, h.statusStore.read()?.state)

        val brokenActive = h.activeConfigStore.write(ActiveConfig(packageId = "pkg-broken"), notify = false)
        val secondTarget = coordinator.onConfigReload(
            ConfigReloadEvent(
                active = brokenActive,
                settings = VitroSettings.DEFAULT,
                activeChanged = true,
                settingsChanged = false,
            ),
        )
        assertEquals("pkg-broken", h.crashSentinel.checkForCrash()?.packageId)

        coordinator.onEngineFrameStats(
            FrameStats(
                hdrFormat = HdrFormat.RGBA16F,
                state = RenderState.ERROR,
                glRenderer = "TestGPU",
                errorMessage = "COMPILE: line 12 syntax error",
                framesRendered = 2L,
                appliedConfigRevision = secondTarget.dispatchSeq,
                activePackageId = "pkg-good",
            ),
            isAuthoritative = true,
        )

        assertNull(h.crashSentinel.checkForCrash())
        val status = h.statusStore.read()
        assertEquals(WallpaperState.ERROR, status?.state)
        assertEquals("COMPILE: line 12 syntax error", status?.message)
        assertEquals("pkg-broken", status?.packageId)
        assertEquals(brokenActive.revision, status?.appliedRevision)
    }

    @Test
    fun previewEngineTierIsCappedAtBalanced() {
        assertEquals(TierProfile.BATTERY, effectiveTierForEngine(TierProfile.BATTERY, isPreview = true))
        assertEquals(TierProfile.BALANCED, effectiveTierForEngine(TierProfile.BALANCED, isPreview = true))
        assertEquals(TierProfile.BALANCED, effectiveTierForEngine(TierProfile.ULTRA, isPreview = true))

        assertEquals(TierProfile.BATTERY, effectiveTierForEngine(TierProfile.BATTERY, isPreview = false))
        assertEquals(TierProfile.BALANCED, effectiveTierForEngine(TierProfile.BALANCED, isPreview = false))
        assertEquals(TierProfile.ULTRA, effectiveTierForEngine(TierProfile.ULTRA, isPreview = false))
    }

    @Test
    fun healthyFramesClearSentinelOnlyAfterThreeSecondsAndFrameAdvance() {
        val h = newHarness()
        installMinimalPackage(h.packageStore, "healthy-pkg")
        h.activeConfigStore.write(ActiveConfig(packageId = "healthy-pkg"), notify = false)

        val coordinator = WallpaperCoordinator(
            activeConfigStore = h.activeConfigStore,
            settingsStore = h.settingsStore,
            statusStore = h.statusStore,
            crashSentinel = h.crashSentinel,
            packageLoader = PackageStoreSnapshotLoader(h.packageStore),
        )

        val target = coordinator.initialize()
        assertNotNull(h.crashSentinel.checkForCrash())

        // First stats event after package load (frame count baseline)
        coordinator.onEngineFrameStats(
            FrameStats(
                state = RenderState.OK,
                framesRendered = 0L,
                appliedConfigRevision = target.dispatchSeq,
            ),
            isAuthoritative = true,
        )
        h.clock.nowMs += 3_500L
        // No frame advance since baseline -> sentinel stays armed
        coordinator.onEngineFrameStats(
            FrameStats(
                state = RenderState.OK,
                framesRendered = 0L,
                appliedConfigRevision = target.dispatchSeq,
            ),
            isAuthoritative = true,
        )
        assertNotNull(h.crashSentinel.checkForCrash())

        // Frame advanced after 3 s -> sentinel clears
        coordinator.onEngineFrameStats(
            FrameStats(
                state = RenderState.OK,
                framesRendered = 1L,
                appliedConfigRevision = target.dispatchSeq,
            ),
            isAuthoritative = true,
        )
        assertNull(h.crashSentinel.checkForCrash())
    }

    @Test
    fun duplicateSteadyStateStatsDoNotRewriteStatusFile() {
        val h = newHarness()
        installMinimalPackage(h.packageStore, "dedupe-pkg")
        h.activeConfigStore.write(ActiveConfig(packageId = "dedupe-pkg"), notify = false)

        var writeCount = 0
        val countingStatusStore = WallpaperStatusStore(paths = h.paths, clock = h.clock) {
            writeCount++
        }
        val coordinator = WallpaperCoordinator(
            activeConfigStore = h.activeConfigStore,
            settingsStore = h.settingsStore,
            statusStore = countingStatusStore,
            crashSentinel = h.crashSentinel,
            packageLoader = PackageStoreSnapshotLoader(h.packageStore),
        )

        val target = coordinator.initialize()
        val stats1 = FrameStats(
            hdrFormat = HdrFormat.RGBA16F,
            state = RenderState.OK,
            glRenderer = "TestGPU",
            framesRendered = 1L,
            appliedConfigRevision = target.dispatchSeq,
        )
        val stats2 = stats1.copy(framesRendered = 60L, fps = 60f)

        coordinator.onEngineFrameStats(stats1, isAuthoritative = true)
        coordinator.onEngineFrameStats(stats2, isAuthoritative = true)
        assertEquals(1, writeCount)
        assertTrue(h.paths.wallpaperStatusFile.isFile)
    }

    @Test
    fun powerGovernorCapChangesPropagateLiveWithoutTouchingPackageOrSentinel() {
        val h = newHarness()
        val snapshot = installMinimalPackage(h.packageStore, "gov-pkg")
        h.activeConfigStore.write(ActiveConfig(packageId = "gov-pkg"), notify = false)
        h.settingsStore.write(VitroSettings(tier = TierProfile.ULTRA, autoBattery = true), notify = false)

        val coordinator = WallpaperCoordinator(
            activeConfigStore = h.activeConfigStore,
            settingsStore = h.settingsStore,
            statusStore = h.statusStore,
            crashSentinel = h.crashSentinel,
            packageLoader = PackageStoreSnapshotLoader(h.packageStore),
        )

        val initial = coordinator.initialize()
        assertEquals(TierProfile.ULTRA, initial.baseTier)
        assertNull(initial.governorReason)
        assertEquals("gov-pkg", h.crashSentinel.checkForCrash()?.packageId)

        // No-op snapshot returns null and does not bump dispatchSeq.
        val unchanged = coordinator.onPowerSnapshot(PowerSnapshot(batteryPercent = 80))
        assertNull(unchanged)
        assertEquals(initial.dispatchSeq, coordinator.currentTarget().dispatchSeq)

        // Thermal MODERATE is ignored while autoAdaptive is OFF (unwired in Stage 2.5A).
        val moderateIgnored = coordinator.onPowerSnapshot(
            PowerSnapshot(batteryPercent = 80, thermalLevel = ThermalLevel.MODERATE),
        )
        assertNull(moderateIgnored)
        assertEquals(TierProfile.ULTRA, coordinator.currentTarget().baseTier)
        assertNull(coordinator.currentTarget().governorReason)

        // Thermal SEVERE drops ULTRA -> BATTERY unconditionally while keeping package & sentinel intact.
        val thermalDrop = coordinator.onPowerSnapshot(
            PowerSnapshot(batteryPercent = 80, thermalLevel = ThermalLevel.SEVERE),
        )
        assertNotNull(thermalDrop)
        assertEquals(TierProfile.BATTERY, thermalDrop?.baseTier)
        assertEquals("Thermal", thermalDrop?.governorReason)
        assertEquals(snapshot.loaded, thermalDrop?.loadedPackage)
        assertEquals(TierProfile.BATTERY, thermalDrop?.toRenderConfig(isPreview = true)?.effectiveTier)
        assertEquals("gov-pkg", h.crashSentinel.checkForCrash()?.packageId)

        // Clearing thermal restores ULTRA before testing battery hysteresis.
        val thermalCleared = coordinator.onPowerSnapshot(
            PowerSnapshot(batteryPercent = 80, thermalLevel = ThermalLevel.NONE),
        )
        assertNotNull(thermalCleared)
        assertEquals(TierProfile.ULTRA, thermalCleared?.baseTier)
        assertNull(thermalCleared?.governorReason)

        // Battery <= 20% drops ULTRA -> BATTERY.
        val batteryDrop = coordinator.onPowerSnapshot(
            PowerSnapshot(batteryPercent = 20, isCharging = false, thermalLevel = ThermalLevel.NONE),
        )
        assertNotNull(batteryDrop)
        assertEquals(TierProfile.BATTERY, batteryDrop?.baseTier)
        assertEquals("Auto: battery 20%", batteryDrop?.governorReason)
        assertEquals(TierProfile.BATTERY, batteryDrop?.toRenderConfig(isPreview = true)?.effectiveTier)

        // 22% stays capped (hysteresis) -> returns null, updates reason text only.
        assertNull(coordinator.onPowerSnapshot(PowerSnapshot(batteryPercent = 22, isCharging = false)))
        assertEquals(TierProfile.BATTERY, coordinator.currentTarget().baseTier)
        assertEquals("Auto: battery 22%", coordinator.currentTarget().governorReason)

        // Charging restores ULTRA for live, BALANCED for preview.
        val restored = coordinator.onPowerSnapshot(PowerSnapshot(batteryPercent = 22, isCharging = true))
        assertNotNull(restored)
        assertEquals(TierProfile.ULTRA, restored?.baseTier)
        assertNull(restored?.governorReason)
        assertEquals(TierProfile.ULTRA, restored?.toRenderConfig(isPreview = false)?.effectiveTier)
        assertEquals(TierProfile.BALANCED, restored?.toRenderConfig(isPreview = true)?.effectiveTier)
    }

    @Test
    fun toRenderConfigPropagatesGovernorReasonForLiveAndPreview() {
        val base = ResolvedWallpaperTarget(
            dispatchSeq = 7L,
            activeRevision = 3L,
            activePackageId = "gov-pkg",
            loadedPackage = null,
            installedPackage = null,
            paramValues = emptyMap(),
            postOverride = null,
            baseTier = TierProfile.BATTERY,
            safeModeReason = null,
            governorReason = "Thermal",
        )

        val liveThermal = base.toRenderConfig(isPreview = false)
        val previewThermal = base.toRenderConfig(isPreview = true)
        assertEquals("Thermal", liveThermal.governorReason)
        assertEquals("Thermal", previewThermal.governorReason)
        assertEquals(TierProfile.BATTERY, liveThermal.effectiveTier)
        assertEquals(TierProfile.BATTERY, previewThermal.effectiveTier)

        val batteryCfg = base.copy(governorReason = "Auto: battery 20%").toRenderConfig(isPreview = false)
        assertEquals("Auto: battery 20%", batteryCfg.governorReason)

        val clearedCfg = base.copy(governorReason = null).toRenderConfig(isPreview = true)
        assertNull(clearedCfg.governorReason)
    }

    companion object {
        private const val VALID_FRAG = """#version 300 es
precision highp float;
in vec2 vUv;
out vec4 fragColor;
void main() { fragColor = vec4(vUv, 0.0, 1.0); }
"""
    }
}
