package com.izakfoster.vitro.wallpaper

import android.content.ComponentCallbacks2
import android.content.Context
import android.os.Handler
import android.os.HandlerThread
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
import com.izakfoster.vitro.signals.ThermalStatus
import java.io.Closeable
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lightweight handle exposed by each active wallpaper engine so [WallpaperSession] can push
 * configs and memory trims without holding GL or View references.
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
    private val lifecycleLock = Any()
    private val engines = CopyOnWriteArrayList<WallpaperEngineHandle>()
    private val initialized = AtomicBoolean(false)
    private val initializedLatch = CountDownLatch(1)

    @Volatile
    private var closed: Boolean = false

    @Volatile
    private var latestThermalStatus: ThermalStatus = ThermalStatus.UNAVAILABLE

    // Accessed only on ioThread
    private var ioHandler: Handler? = null
    private var configSync: ConfigSync? = null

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

    internal fun currentThermalStatus(): ThermalStatus = latestThermalStatus

    fun onPowerSnapshot(snapshot: PowerSnapshot) {
        latestThermalStatus = snapshot.thermalStatus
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

    companion object {
        private const val TAG = "VitroWallpaperSession"
    }
}
