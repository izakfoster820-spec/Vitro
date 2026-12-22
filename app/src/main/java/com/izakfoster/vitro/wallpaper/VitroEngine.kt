package com.izakfoster.vitro.wallpaper

import android.app.WallpaperColors
import android.graphics.PixelFormat
import android.os.PowerManager
import android.util.Log
import android.view.Surface
import android.view.SurfaceHolder
import com.izakfoster.vitro.gl.DefaultGlCapsProvider
import com.izakfoster.vitro.gl.RenderConfig
import com.izakfoster.vitro.gl.RenderThread
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Per-engine wallpaper controller owning one dedicated [RenderThread] so live and system
 * preview engines never share an EGL context (§1.1, §3.1).
 *
 * Delegated to by [VitroWallpaperService]'s inner `Engine` subclass because
 * `android.service.wallpaper.WallpaperService.Engine` is a Java non-static inner class.
 * Every callback catches [Throwable] so engine lifecycle bugs or driver quirks never crash
 * the `:wallpaper` process or cause the system to revert the user's wallpaper.
 */
class VitroEngine(
    private val engineId: Long,
    private val session: WallpaperSession,
    private val powerManager: PowerManager?,
    private val isPreviewProvider: () -> Boolean,
    private val notifyColorsChangedCallback: () -> Unit,
) {

    private val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private var renderThread: RenderThread? = null
    private var attachedSurface: Surface? = null
    private var surfaceAttached: Boolean = false
    private var surfaceValid: Boolean = false
    private var engineVisible: Boolean = false
    private var lastGateOpen: Boolean = false

    @Volatile
    private var destroyed: Boolean = false

    private val handle = object : WallpaperEngineHandle {
        override val id: Long = engineId
        override val isPreview: Boolean
            get() = isPreviewProvider()

        override fun applyConfig(config: RenderConfig) {
            if (!destroyed) {
                renderThread?.applyConfig(config)
            }
        }

        override fun trimMemory() {
            if (!destroyed) {
                renderThread?.trimMemory()
            }
        }

        override fun notifyColorsChangedSafe() {
            if (!destroyed) {
                runCatching {
                    notifyColorsChangedCallback()
                }.onFailure { t ->
                    Log.e(TAG, "notifyColorsChanged failed for engine=$engineId", t)
                }
            }
        }
    }

    fun onCreate(surfaceHolder: SurfaceHolder?) {
        runCatching {
            surfaceHolder?.setFormat(PixelFormat.RGBX_8888)

            val role = if (isPreviewProvider()) "Preview" else "Live"
            val thread = RenderThread("VitroRender-$role-$engineId", DefaultGlCapsProvider)
            renderThread = thread

            engineScope.launch {
                thread.stats.collect { stats ->
                    if (!destroyed) {
                        session.onEngineStats(handle, stats)
                    }
                }
            }
            session.registerEngine(handle)
        }.onFailure { t ->
            Log.e(TAG, "onCreate failed for engine=$engineId", t)
        }
    }

    fun onSurfaceCreated(holder: SurfaceHolder?) {
        runCatching {
            holder?.setFormat(PixelFormat.RGBX_8888)
        }.onFailure { t ->
            Log.e(TAG, "onSurfaceCreated failed for engine=$engineId", t)
        }
    }

    fun onSurfaceChanged(holder: SurfaceHolder?, width: Int, height: Int) {
        runCatching {
            val surface = holder?.surface
            val rt = renderThread
            if (surface == null || rt == null || width <= 0 || height <= 0 || !surface.isValid) {
                surfaceValid = false
                updateRenderGate()
                return@runCatching
            }

            surfaceValid = true
            if (!surfaceAttached || attachedSurface !== surface) {
                surfaceAttached = true
                attachedSurface = surface
                rt.attachSurface(surface, width, height)
            } else {
                rt.resize(width, height)
            }
            updateRenderGate()
        }.onFailure { t ->
            Log.e(TAG, "onSurfaceChanged failed for engine=$engineId", t)
        }
    }

    fun onSurfaceRedrawNeeded() {
        runCatching {
            renderThread?.drawFrameBlocking(REDRAW_TIMEOUT_MS)
        }.onFailure { t ->
            Log.e(TAG, "onSurfaceRedrawNeeded failed for engine=$engineId", t)
        }
    }

    fun onSurfaceDestroyed() {
        runCatching {
            surfaceValid = false
            surfaceAttached = false
            attachedSurface = null
            updateRenderGate()
            renderThread?.detachSurfaceBlocking(DETACH_TIMEOUT_MS)
        }.onFailure { t ->
            Log.e(TAG, "onSurfaceDestroyed failed for engine=$engineId", t)
        }
    }

    fun onVisibilityChanged(visible: Boolean) {
        runCatching {
            engineVisible = visible
            updateRenderGate()
        }.onFailure { t ->
            Log.e(TAG, "onVisibilityChanged failed for engine=$engineId", t)
        }
    }

    fun onOffsetsChanged() {
        // Uniforms stay neutral in Strike 3B; scroll smoothing lands in Strike 4.
    }

    fun onComputeColors(): WallpaperColors {
        return runCatching {
            session.currentWallpaperColors()
        }.getOrElse { t ->
            Log.e(TAG, "onComputeColors failed for engine=$engineId", t)
            WallpaperSession.DEFAULT_WALLPAPER_COLORS
        }
    }

    fun onDestroy() {
        runCatching {
            destroyed = true
            lastGateOpen = false
            session.unregisterEngine(handle)
            engineScope.cancel()
            renderThread?.release()
            renderThread = null
            attachedSurface = null
            surfaceAttached = false
            surfaceValid = false
        }.onFailure { t ->
            Log.e(TAG, "onDestroy failed for engine=$engineId", t)
        }
    }

    private fun updateRenderGate() {
        val interactive = powerManager?.isInteractive ?: true
        val open = !destroyed && engineVisible && interactive && surfaceValid
        if (open && !lastGateOpen) {
            session.requestGateOpenCheck()
        }
        lastGateOpen = open
        renderThread?.setGate(open)
    }

    companion object {
        private const val TAG = "VitroEngine"
        private const val REDRAW_TIMEOUT_MS: Long = 250L
        private const val DETACH_TIMEOUT_MS: Long = 1_000L
    }
}
