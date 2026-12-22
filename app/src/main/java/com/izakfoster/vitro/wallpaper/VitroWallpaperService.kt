package com.izakfoster.vitro.wallpaper

import android.app.WallpaperColors
import android.os.PowerManager
import android.service.wallpaper.WallpaperService
import android.view.SurfaceHolder
import java.util.concurrent.atomic.AtomicLong

/**
 * Isolated `:wallpaper` process entry point owning one service-scoped [WallpaperSession]
 * shared across live and system preview [VitroEngine] instances (§1.1, §3.1, §5.3).
 */
class VitroWallpaperService : WallpaperService() {

    private val engineIds = AtomicLong(1L)
    private var session: WallpaperSession? = null

    override fun onCreate() {
        super.onCreate()
        val created = WallpaperSession(this, requireEngineForOkStatus = true)
        created.start()
        session = created
    }

    override fun onCreateEngine(): Engine {
        val activeSession = session ?: WallpaperSession(this, requireEngineForOkStatus = true).also {
            it.start()
            session = it
        }
        val powerManager = getSystemService(PowerManager::class.java)
        return EngineAdapter(
            engineId = engineIds.getAndIncrement(),
            activeSession = activeSession,
            powerManager = powerManager,
        )
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        session?.onTrimMemory(level)
    }

    override fun onDestroy() {
        session?.close()
        session = null
        super.onDestroy()
    }

    private inner class EngineAdapter(
        engineId: Long,
        activeSession: WallpaperSession,
        powerManager: PowerManager?,
    ) : Engine() {
        private val delegate = VitroEngine(
            engineId = engineId,
            session = activeSession,
            powerManager = powerManager,
            isPreviewProvider = { isPreview },
            notifyColorsChangedCallback = { notifyColorsChanged() },
        )

        override fun onCreate(surfaceHolder: SurfaceHolder?) {
            super.onCreate(surfaceHolder)
            try {
                setTouchEventsEnabled(false)
                setOffsetNotificationsEnabled(true)
            } catch (_: Throwable) {
                // Defensive: never throw from WallpaperService.Engine callbacks.
            }
            delegate.onCreate(surfaceHolder)
        }

        override fun onSurfaceCreated(holder: SurfaceHolder?) {
            super.onSurfaceCreated(holder)
            delegate.onSurfaceCreated(holder)
        }

        override fun onSurfaceChanged(holder: SurfaceHolder?, format: Int, width: Int, height: Int) {
            super.onSurfaceChanged(holder, format, width, height)
            delegate.onSurfaceChanged(holder, width, height)
        }

        override fun onSurfaceRedrawNeeded(holder: SurfaceHolder?) {
            super.onSurfaceRedrawNeeded(holder)
            delegate.onSurfaceRedrawNeeded()
        }

        override fun onSurfaceDestroyed(holder: SurfaceHolder?) {
            delegate.onSurfaceDestroyed()
            super.onSurfaceDestroyed(holder)
        }

        override fun onVisibilityChanged(visible: Boolean) {
            super.onVisibilityChanged(visible)
            delegate.onVisibilityChanged(visible)
        }

        override fun onOffsetsChanged(
            xOffset: Float,
            yOffset: Float,
            xOffsetStep: Float,
            yOffsetStep: Float,
            xPixelOffset: Int,
            yPixelOffset: Int,
        ) {
            delegate.onOffsetsChanged()
        }

        override fun onComputeColors(): WallpaperColors = delegate.onComputeColors()

        override fun onDestroy() {
            delegate.onDestroy()
            super.onDestroy()
        }
    }
}
