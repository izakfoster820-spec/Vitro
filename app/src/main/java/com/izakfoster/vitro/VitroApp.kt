package com.izakfoster.vitro

import android.app.Application

/**
 * Minimal, lazy Application entry point shared by the UI process and the future
 * `:wallpaper` process. Process-specific work is gated by [isMainProcess] so
 * `:wallpaper` never executes UI or importer startup tasks.
 */
class VitroApp : Application() {

    val isMainProcess: Boolean by lazy {
        getProcessName() == packageName
    }
}
