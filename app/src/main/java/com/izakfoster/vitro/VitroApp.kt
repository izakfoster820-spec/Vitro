package com.izakfoster.vitro

import android.app.Application
import com.izakfoster.vitro.core.VitroPaths
import com.izakfoster.vitro.pkg.PackageStore

/**
 * Minimal, lazy Application entry point shared by the UI process and the
 * `:wallpaper` process. Process-specific work is gated by [isMainProcess] so
 * `:wallpaper` never executes UI or importer startup tasks.
 */
class VitroApp : Application() {

    val isMainProcess: Boolean by lazy {
        getProcessName() == packageName
    }

    override fun onCreate() {
        super.onCreate()
        if (isMainProcess) {
            try {
                PackageStore(VitroPaths(filesDir, cacheDir)).startupCleanup(isMainProcess = true)
            } catch (_: Throwable) {
                // Keep Application.onCreate non-fatal on unexpected filesystem errors.
            }
        }
    }
}
