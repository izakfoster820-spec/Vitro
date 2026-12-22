package com.izakfoster.vitro

import android.app.Application
import android.os.StrictMode
import com.izakfoster.vitro.core.VitroPaths
import com.izakfoster.vitro.data.ActiveConfigStore
import com.izakfoster.vitro.data.PresetStore
import com.izakfoster.vitro.data.SettingsStore
import com.izakfoster.vitro.data.WallpaperStatusStore
import com.izakfoster.vitro.pkg.GlValidator
import com.izakfoster.vitro.pkg.PackageImporter
import com.izakfoster.vitro.pkg.PackageStore
import com.izakfoster.vitro.signals.PowerGovernor
import com.izakfoster.vitro.ui.common.ThumbnailCache

/**
 * Hand-written, lazy UI-process-only dependency container (zero Hilt/Koin per §1.3).
 * Never access from the `:wallpaper` process.
 */
class AppGraph(app: Application) {
    val paths: VitroPaths = VitroPaths(app.filesDir, app.cacheDir)
    val packageStore: PackageStore = PackageStore(paths)
    val glValidator: GlValidator = GlValidator()
    val packageImporter: PackageImporter = PackageImporter(
        paths = paths,
        store = packageStore,
        shaderValidator = glValidator,
    )
    val presetStore: PresetStore = PresetStore(paths)
    val settingsStore: SettingsStore = SettingsStore.withBroadcast(app, paths)
    val activeConfigStore: ActiveConfigStore = ActiveConfigStore.withBroadcast(app, paths)
    val wallpaperStatusStore: WallpaperStatusStore = WallpaperStatusStore(paths = paths)
    val powerGovernor: PowerGovernor = PowerGovernor()
    val thumbnailCache: ThumbnailCache = ThumbnailCache()
}

/**
 * Minimal, lazy Application entry point shared by the UI process and the
 * `:wallpaper` process. Process-specific work is gated by [isMainProcess] so
 * `:wallpaper` never executes UI or importer startup tasks.
 */
class VitroApp : Application() {

    val isMainProcess: Boolean by lazy {
        getProcessName() == packageName
    }

    val appGraph: AppGraph by lazy {
        check(isMainProcess) { "AppGraph is UI-process-only and must not be accessed in :wallpaper." }
        AppGraph(this)
    }

    override fun onCreate() {
        super.onCreate()
        if (isMainProcess) {
            try {
                PackageStore(VitroPaths(filesDir, cacheDir)).startupCleanup(isMainProcess = true)
            } catch (_: Throwable) {
                // Keep Application.onCreate non-fatal on unexpected filesystem errors.
            }
            if (BuildConfig.DEBUG) {
                enableDebugStrictMode()
            }
        }
    }

    private fun enableDebugStrictMode() {
        StrictMode.setThreadPolicy(
            StrictMode.ThreadPolicy.Builder()
                .detectDiskReads()
                .detectDiskWrites()
                .detectNetwork()
                .penaltyLog()
                .build(),
        )
        StrictMode.setVmPolicy(
            StrictMode.VmPolicy.Builder()
                .detectLeakedClosableObjects()
                .detectActivityLeaks()
                .penaltyLog()
                .build(),
        )
    }
}
