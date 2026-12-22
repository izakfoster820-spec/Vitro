package com.izakfoster.vitro.wallpaper

import android.app.WallpaperColors
import android.content.ComponentCallbacks2
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import com.izakfoster.vitro.core.VitroPaths
import com.izakfoster.vitro.data.ActiveConfigStore
import com.izakfoster.vitro.data.ConfigSync
import com.izakfoster.vitro.data.SettingsStore
import com.izakfoster.vitro.data.VitroSettings
import com.izakfoster.vitro.data.WallpaperStatusStore
import com.izakfoster.vitro.gl.FrameStats
import com.izakfoster.vitro.gl.RenderConfig
import com.izakfoster.vitro.pkg.PackageStore
import com.izakfoster.vitro.signals.PowerSnapshot
import java.io.Closeable
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lightweight handle exposed by each active wallpaper engine so [WallpaperSession] can push
 * configs, memory trims, and color-change notifications without holding GL or View references.
 */
interface WallpaperEngineHandle {
    val id: Long
    val isPreview: Boolean
    fun applyConfig(config: RenderConfig)
    fun applySettings(settings: VitroSettings) {}
    fun onScreenOn(keyguardLocked: Boolean) {}
    fun onScreenOff() {}
    fun onUserPresent() {}
    fun trimMemory()
    fun notifyColorsChangedSafe()
}

/**
 * Service-scoped cross-process runtime shared by [VitroWallpaperService] and the debug-only
 * `:wallpaper` sync test service.
 *
 * Owns one background `HandlerThread("VitroWallpaperIo")`, one [ConfigSync], one
 * [WallpaperCoordinator], and the active engine registry so zero disk I/O, JSON parsing,
 * or bitmap decoding ever runs on the main thread.
 */
class WallpaperSession(
    context: Context,
    requireEngineForOkStatus: Boolean = true,
) : Closeable {
    private val appContext: Context = context.applicationContext ?: context
    private val paths = VitroPaths(appContext.filesDir, appContext.cacheDir)
    private val packageStore = PackageStore(paths)
    private val activeConfigStore = ActiveConfigStore(paths)
    private val settingsStore = SettingsStore(paths)
    private val statusStore = WallpaperStatusStore.withBroadcast(appContext, paths)
    private val crashSentinel = CrashSentinel(paths)

    private val coordinator = WallpaperCoordinator(
        activeConfigStore = activeConfigStore,
        settingsStore = settingsStore,
        statusStore = statusStore,
        crashSentinel = crashSentinel,
        packageLoader = PackageStoreSnapshotLoader(packageStore),
        requireEngineForOkStatus = requireEngineForOkStatus,
    )

    private val ioThread = HandlerThread("VitroWallpaperIo")
    private val mainHandler = Handler(Looper.getMainLooper())
    private val lifecycleLock = Any()
    private val engines = CopyOnWriteArrayList<WallpaperEngineHandle>()
    private val initialized = AtomicBoolean(false)
    private val initializedLatch = CountDownLatch(1)

    @Volatile
    private var closed: Boolean = false

    @Volatile
    private var cachedWallpaperColors: WallpaperColors = DEFAULT_WALLPAPER_COLORS

    // Accessed only on ioThread
    private var ioHandler: Handler? = null
    private var configSync: ConfigSync? = null
    private var lastColorsPackageId: String? = null
    private var lastColorsPreviewPath: String? = null
    private var lastColorsPreviewMtime: Long = -1L

    private val gateOpenCheckRunnable = Runnable {
        if (closed || !initialized.get()) return@Runnable
        runCatching {
            configSync?.checkGateOpen()
        }.onFailure { t ->
            Log.e(TAG, "Gate-open config check failed", t)
        }
    }

    fun start() {
        synchronized(lifecycleLock) {
            if (closed || ioHandler != null) return
            ioThread.start()
            val handler = Handler(ioThread.looper)
            ioHandler = handler
            val sync = ConfigSync(
                context = appContext,
                paths = paths,
                activeConfigStore = activeConfigStore,
                settingsStore = settingsStore,
                handler = handler,
                onReload = { event ->
                    handleReloadOnIo(event)
                },
            )
            configSync = sync
            handler.post { initializeOnIo(sync) }
        }
    }

    fun awaitInitialized(timeoutMs: Long): Boolean {
        return try {
            initializedLatch.await(timeoutMs.coerceAtLeast(1L), TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }

    fun currentWallpaperColors(): WallpaperColors = cachedWallpaperColors

    fun requestGateOpenCheck() {
        val handler = ioHandler ?: return
        if (closed) return
        handler.removeCallbacks(gateOpenCheckRunnable)
        handler.postAtFrontOfQueue(gateOpenCheckRunnable)
    }

    fun registerEngine(handle: WallpaperEngineHandle) {
        if (closed) return
        engines.addIfAbsent(handle)
        val handler = ioHandler ?: return
        handler.post {
            if (closed || !initialized.get()) return@post
            val target = coordinator.currentTarget()
            runCatching {
                handle.applySettings(target.settings)
                handle.applyConfig(target.toRenderConfig(handle.isPreview))
            }.onFailure { t ->
                Log.e(TAG, "Failed to push initial config to engine ${handle.id}", t)
            }
        }
    }

    fun unregisterEngine(handle: WallpaperEngineHandle) {
        engines.remove(handle)
    }

    fun onPowerSnapshot(snapshot: PowerSnapshot) {
        val handler = ioHandler ?: return
        if (closed) return
        handler.post {
            if (closed) return@post
            runCatching {
                val updated = coordinator.onPowerSnapshot(snapshot)
                if (updated != null && initialized.get()) {
                    dispatchToEngines(updated)
                }
            }.onFailure { t ->
                Log.e(TAG, "Failed to apply power snapshot", t)
            }
        }
    }

    fun onScreenOn(keyguardLocked: Boolean) {
        if (closed) return
        for (engine in engines) {
            runCatching {
                engine.onScreenOn(keyguardLocked)
            }.onFailure { t ->
                Log.e(TAG, "Failed to dispatch onScreenOn to engine ${engine.id}", t)
            }
        }
    }

    fun onScreenOff() {
        if (closed) return
        for (engine in engines) {
            runCatching {
                engine.onScreenOff()
            }.onFailure { t ->
                Log.e(TAG, "Failed to dispatch onScreenOff to engine ${engine.id}", t)
            }
        }
    }

    fun onUserPresent() {
        if (closed) return
        for (engine in engines) {
            runCatching {
                engine.onUserPresent()
            }.onFailure { t ->
                Log.e(TAG, "Failed to dispatch onUserPresent to engine ${engine.id}", t)
            }
        }
    }

    fun onEngineStats(handle: WallpaperEngineHandle, stats: FrameStats) {
        val handler = ioHandler ?: return
        if (closed) return
        handler.post {
            if (closed || !initialized.get()) return@post
            val hasLiveEngine = engines.any { !it.isPreview }
            val isAuthoritative = !handle.isPreview || !hasLiveEngine
            runCatching {
                coordinator.onEngineFrameStats(stats, isAuthoritative)
            }.onFailure { t ->
                Log.e(TAG, "Failed to process engine frame stats", t)
            }
        }
    }

    fun onTrimMemory(level: Int) {
        if (closed || level < ComponentCallbacks2.TRIM_MEMORY_BACKGROUND) return
        for (engine in engines) {
            runCatching {
                engine.trimMemory()
            }.onFailure { t ->
                Log.e(TAG, "Failed to trim memory for engine ${engine.id}", t)
            }
        }
    }

    override fun close() {
        val syncToClose: ConfigSync?
        synchronized(lifecycleLock) {
            if (closed) return
            closed = true
            syncToClose = configSync
            configSync = null
        }
        // Close ConfigSync synchronously so BroadcastReceiver unregisters before Service.onDestroy returns.
        runCatching {
            syncToClose?.close()
        }.onFailure { t ->
            Log.e(TAG, "Failed to close ConfigSync", t)
        }
        engines.clear()
        initializedLatch.countDown()
        ioHandler?.removeCallbacksAndMessages(null)
        ioThread.quitSafely()
    }

    private fun initializeOnIo(sync: ConfigSync) {
        try {
            synchronized(lifecycleLock) {
                if (closed) return
                sync.start()
            }
            val target = coordinator.initialize()
            val settingsRev = settingsStore.readOrNull()?.revision
            sync.markApplied(activeRevision = target.activeRevision, settingsRevision = settingsRev)
            initialized.set(true)
            updateWallpaperColorsOnIo(target, notifyEngines = false)
            dispatchToEngines(target)
        } catch (t: Throwable) {
            Log.e(TAG, "WallpaperSession startup initialization failed", t)
        } finally {
            initializedLatch.countDown()
        }
    }

    private fun handleReloadOnIo(event: com.izakfoster.vitro.data.ConfigReloadEvent) {
        if (closed) return
        try {
            val target = coordinator.onConfigReload(event)
            updateWallpaperColorsOnIo(target, notifyEngines = true)
            dispatchToEngines(target)
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to apply config reload", t)
        }
    }

    private fun dispatchToEngines(target: ResolvedWallpaperTarget) {
        if (closed) return
        for (engine in engines) {
            runCatching {
                engine.applySettings(target.settings)
                engine.applyConfig(target.toRenderConfig(engine.isPreview))
            }.onFailure { t ->
                Log.e(TAG, "Failed to dispatch config to engine ${engine.id}", t)
            }
        }
    }

    private fun updateWallpaperColorsOnIo(target: ResolvedWallpaperTarget, notifyEngines: Boolean) {
        val packageId = if (target.loadedPackage != null) target.activePackageId else null
        val previewFile = if (target.loadedPackage != null) target.installedPackage?.previewFile else null
        val previewPath = previewFile?.absolutePath
        val previewMtime = if (previewFile != null && previewFile.isFile) previewFile.lastModified() else -1L

        if (packageId == lastColorsPackageId &&
            previewPath == lastColorsPreviewPath &&
            previewMtime == lastColorsPreviewMtime
        ) {
            return
        }

        lastColorsPackageId = packageId
        lastColorsPreviewPath = previewPath
        lastColorsPreviewMtime = previewMtime

        cachedWallpaperColors = decodeWallpaperColorsOrDefault(previewFile)
        if (notifyEngines && !closed) {
            mainHandler.post {
                if (closed) return@post
                for (engine in engines) {
                    runCatching {
                        engine.notifyColorsChangedSafe()
                    }.onFailure { t ->
                        Log.e(TAG, "Failed to notify colors changed for engine ${engine.id}", t)
                    }
                }
            }
        }
    }

    private fun decodeWallpaperColorsOrDefault(previewFile: File?): WallpaperColors {
        if (previewFile == null || !previewFile.isFile) {
            return DEFAULT_WALLPAPER_COLORS
        }
        var bitmap: Bitmap? = null
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(previewFile.absolutePath, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                return DEFAULT_WALLPAPER_COLORS
            }
            var sampleSize = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / sampleSize > COLOR_PREVIEW_MAX_EDGE_PX) {
                sampleSize *= 2
            }
            val decodeOpts = BitmapFactory.Options().apply {
                inSampleSize = sampleSize
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            bitmap = BitmapFactory.decodeFile(previewFile.absolutePath, decodeOpts)
                ?: return DEFAULT_WALLPAPER_COLORS
            WallpaperColors.fromBitmap(bitmap)
        } catch (_: Throwable) {
            DEFAULT_WALLPAPER_COLORS
        } finally {
            bitmap?.recycle()
        }
    }

    companion object {
        private const val TAG = "VitroWallpaperSession"
        private const val OBSIDIAN_COLOR: Int = 0xFF09090B.toInt()
        private const val COLOR_PREVIEW_MAX_EDGE_PX: Int = 128

        val DEFAULT_WALLPAPER_COLORS: WallpaperColors = WallpaperColors(
            Color.valueOf(OBSIDIAN_COLOR),
            null,
            null,
        )
    }
}
