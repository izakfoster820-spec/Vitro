package com.izakfoster.vitro.wallpaper

import android.app.WallpaperColors
import android.content.Context
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import android.view.Surface
import android.view.SurfaceHolder
import java.util.concurrent.atomic.AtomicReference
import com.izakfoster.vitro.BuildConfig
import com.izakfoster.vitro.core.Clock
import com.izakfoster.vitro.core.SystemClock
import com.izakfoster.vitro.data.VitroSettings
import com.izakfoster.vitro.debug.Stage23bExperimentLogger
import com.izakfoster.vitro.debug.Stage23bLifecycleTracker
import com.izakfoster.vitro.gl.DefaultGlCapsProvider
import com.izakfoster.vitro.gl.RenderConfig
import com.izakfoster.vitro.gl.RenderThread
import com.izakfoster.vitro.signals.DisplayRotation
import com.izakfoster.vitro.signals.LockSignal
import com.izakfoster.vitro.signals.LockState
import com.izakfoster.vitro.signals.MotionFilter
import com.izakfoster.vitro.signals.MotionSource
import com.izakfoster.vitro.signals.ScrollSmoother
import com.izakfoster.vitro.signals.SpringPhysics
import com.izakfoster.vitro.signals.UniformInputs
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
    context: Context,
    private val engineId: Long,
    private val session: WallpaperSession,
    private val powerManager: PowerManager?,
    private val isPreviewProvider: () -> Boolean,
    private val notifyColorsChangedCallback: () -> Unit,
    private val keyguardLockedProvider: () -> Boolean = { false },
    private val displayRotationProvider: () -> DisplayRotation = { DisplayRotation.ROTATION_0 },
    private val displayRefreshRateSource: com.izakfoster.vitro.gl.DisplayRefreshRateSource? = null,
    private val clock: Clock = SystemClock,
) {
    private val appContext: Context = context.applicationContext ?: context

    private val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val gateLock = Any()

    private val cachedWallpaperColors = AtomicReference<WallpaperColors>(
        WallpaperColorAnalyzer.defaultWallpaperColors(),
    )
    private val lastColorAnalysis = AtomicReference<WallpaperColorAnalysis?>(null)

    private val motionFilter = MotionFilter()
    private val motionSource = MotionSource(context, motionFilter)
    private val scrollSmoother = ScrollSmoother()
    private val springPhysics = SpringPhysics()

    // Render-thread-only scratch buffers and snapshot cache for zero steady-state allocations.
    private val lockScratch = FloatArray(3)
    private val motionScratch = FloatArray(2)
    private val physicsDriveScratch = FloatArray(2)
    private val physicsScratch = FloatArray(2)
    private var lastSampledInputs: UniformInputs = UniformInputs.Neutral
    private var lastKeyguardPollNanos: Long = Long.MIN_VALUE

    @Volatile
    private var lockSignal: LockSignal? = null

    @Volatile
    private var gyroSensitivity: Float = VitroSettings.DEFAULT.gyroSensitivity

    @Volatile
    private var launcherScroll: Boolean = VitroSettings.DEFAULT.launcherScroll

    @Volatile
    private var displayRotation: DisplayRotation = DisplayRotation.ROTATION_0

    private var isPreviewCached: Boolean = false
    private var screenInteractive: Boolean = powerManager?.isInteractive ?: true

    private var renderThread: RenderThread? = null
    private var experimentTracker: Stage23bLifecycleTracker? = null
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
                if (config.loadedPackage == null) {
                    val prev = lastColorAnalysis.getAndSet(null)
                    cachedWallpaperColors.set(WallpaperColorAnalyzer.defaultWallpaperColors())
                    if (prev != null) {
                        postNotifyColorsChanged()
                    }
                }
                renderThread?.applyConfig(config)
            }
        }

        override fun applySettings(settings: VitroSettings) {
            gyroSensitivity = settings.gyroSensitivity
            launcherScroll = settings.launcherScroll
            synchronized(gateLock) {
                val sensorActive = !destroyed && lastGateOpen && gyroSensitivity > 0f
                motionSource.setActive(sensorActive)
                if (gyroSensitivity <= 0f) {
                    springPhysics.reset()
                }
            }
        }

        override fun onScreenOn(keyguardLocked: Boolean) {
            runCatching {
                val interactive: Boolean
                val visible: Boolean
                val surfaceOk: Boolean
                synchronized(gateLock) {
                    screenInteractive = true
                    interactive = true
                    visible = engineVisible
                    surfaceOk = surfaceValid
                }
                if (BuildConfig.DEBUG) {
                    experimentTracker?.onLifecycleEvent(
                        eventType = "SCREEN_ON",
                        visible = visible,
                        screenInteractive = interactive,
                        surfaceValid = surfaceOk,
                        gateOpen = lastGateOpen,
                        detail = "keyguardLocked=$keyguardLocked",
                    )
                }
                if (!isPreviewCached) {
                    lockSignal?.screenOn(keyguardLocked)
                }
                updateRenderGate()
            }.onFailure { t ->
                Log.e(TAG, "onScreenOn failed for engine=$engineId", t)
            }
        }

        override fun onScreenOff() {
            runCatching {
                val visible: Boolean
                val surfaceOk: Boolean
                synchronized(gateLock) {
                    screenInteractive = false
                    visible = engineVisible
                    surfaceOk = surfaceValid
                }
                if (BuildConfig.DEBUG) {
                    experimentTracker?.onLifecycleEvent(
                        eventType = "SCREEN_OFF",
                        visible = visible,
                        screenInteractive = false,
                        surfaceValid = surfaceOk,
                        gateOpen = lastGateOpen,
                    )
                }
                if (!isPreviewCached) {
                    lockSignal?.screenOff()
                }
                updateRenderGate()
            }.onFailure { t ->
                Log.e(TAG, "onScreenOff failed for engine=$engineId", t)
            }
        }

        override fun onUserPresent() {
            runCatching {
                if (BuildConfig.DEBUG) {
                    experimentTracker?.onLifecycleEvent(
                        eventType = "USER_PRESENT",
                        visible = engineVisible,
                        screenInteractive = screenInteractive,
                        surfaceValid = surfaceValid,
                        gateOpen = lastGateOpen,
                    )
                }
                if (!isPreviewCached) {
                    lockSignal?.userPresent()
                }
            }.onFailure { t ->
                Log.e(TAG, "onUserPresent failed for engine=$engineId", t)
            }
        }

        override fun trimMemory() {
            if (!destroyed) {
                renderThread?.trimMemory()
            }
        }
    }

    fun onCreate(surfaceHolder: SurfaceHolder?) {
        runCatching {
            surfaceHolder?.setFormat(PixelFormat.RGBX_8888)

            isPreviewCached = isPreviewProvider()
            displayRotation = displayRotationProvider()
            val initialLockState = if (isPreviewCached) {
                LockState.Unlocked
            } else {
                val interactive = powerManager?.isInteractive ?: true
                when {
                    !interactive -> LockState.Off
                    keyguardLockedProvider() -> LockState.Locked
                    else -> LockState.Unlocked
                }
            }
            lockSignal = LockSignal(clock = clock, initialState = initialLockState)

            val role = if (isPreviewCached) "Preview" else "Live"
            val sourceName = if (isPreviewCached) "WallpaperPreview" else "Live"
            val tracker = if (BuildConfig.DEBUG) {
                Stage23bLifecycleTracker(
                    sessionId = Stage23bExperimentLogger.newSessionId(sourceName, "e$engineId"),
                    source = sourceName,
                    clock = clock,
                ).also { experimentTracker = it }
            } else {
                null
            }
            val refreshSource = displayRefreshRateSource
                ?: com.izakfoster.vitro.gl.AndroidDisplayRefreshRateSource.fromContext(appContext)
            val thread = RenderThread(
                name = "VitroRender-$role-$engineId",
                caps = DefaultGlCapsProvider,
                clock = clock,
                displayRefreshRateSource = refreshSource,
                thermalStatusProvider = session::currentThermalStatus,
                experimentTracker = tracker,
            )
            thread.inputSampler = ::sampleInputsOnRenderThread
            thread.onColorSampled = ::handleColorSampleOnRenderThread
            renderThread = thread

            if (BuildConfig.DEBUG) {
                tracker?.onLifecycleEvent(
                    eventType = "ENGINE_CREATE",
                    visible = engineVisible,
                    screenInteractive = screenInteractive,
                    surfaceValid = surfaceValid,
                    gateOpen = lastGateOpen,
                    detail = "engineId=$engineId,isPreview=$isPreviewCached",
                )
            }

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
            displayRotation = displayRotationProvider()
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
            val interactive: Boolean
            val surfaceOk: Boolean
            synchronized(gateLock) {
                engineVisible = visible
                if (visible && (powerManager?.isInteractive == true)) {
                    screenInteractive = true
                }
                interactive = screenInteractive && (powerManager?.isInteractive ?: true)
                surfaceOk = surfaceValid
            }
            if (BuildConfig.DEBUG) {
                experimentTracker?.updateReportedVisibility(visible)
            }
            updateRenderGate()
            if (BuildConfig.DEBUG) {
                experimentTracker?.onVisibilityChanged(
                    visible = visible,
                    screenInteractive = interactive,
                    surfaceValid = surfaceOk,
                    gateOpen = lastGateOpen,
                    reason = "ENGINE_VISIBILITY_CALLBACK",
                )
            }
            if (visible && !isPreviewCached) {
                lockSignal?.keyguardLocked(keyguardLockedProvider())
            }
        }.onFailure { t ->
            Log.e(TAG, "onVisibilityChanged failed for engine=$engineId", t)
        }
    }

    fun onOffsetsChanged(xOffset: Float, xOffsetStep: Float) {
        runCatching {
            if (!isPreviewCached) {
                scrollSmoother.onOffset(xOffset, xOffsetStep)
            }
        }.onFailure { t ->
            Log.e(TAG, "onOffsetsChanged failed for engine=$engineId", t)
        }
    }

    fun onComputeColors(): WallpaperColors {
        return cachedWallpaperColors.get()
    }

    private fun handleColorSampleOnRenderThread(rgba: ByteArray, width: Int, height: Int) {
        if (destroyed) return
        val analysis = WallpaperColorAnalyzer.analyze(rgba, width, height)
        val previous = lastColorAnalysis.get()
        if (!WallpaperColorAnalyzer.isMeaningfullyDifferent(previous, analysis)) {
            return
        }
        lastColorAnalysis.set(analysis)
        cachedWallpaperColors.set(WallpaperColorAnalyzer.toWallpaperColors(analysis))
        postNotifyColorsChanged()
    }

    private fun postNotifyColorsChanged() {
        mainHandler.post {
            if (!destroyed) {
                runCatching {
                    notifyColorsChangedCallback()
                }.onFailure { t ->
                    Log.e(TAG, "notifyColorsChanged failed for engine=$engineId", t)
                }
            }
        }
    }

    fun onDestroy() {
        runCatching {
            synchronized(gateLock) {
                destroyed = true
                lastGateOpen = false
                motionSource.close()
            }
            mainHandler.removeCallbacksAndMessages(null)
            session.unregisterEngine(handle)
            engineScope.cancel()
            renderThread?.inputSampler = null
            renderThread?.onColorSampled = null
            renderThread?.release()
            renderThread = null
            if (BuildConfig.DEBUG) {
                experimentTracker?.onHostDestroyed("ENGINE_DESTROY")
            }
            experimentTracker = null
            attachedSurface = null
            surfaceAttached = false
            surfaceValid = false
        }.onFailure { t ->
            Log.e(TAG, "onDestroy failed for engine=$engineId", t)
        }
    }

    private fun updateRenderGate() {
        val open: Boolean
        val transitionToOpen: Boolean
        val transitionToClosed: Boolean
        val interactive: Boolean
        val visible: Boolean
        val surfaceOk: Boolean
        val rt: RenderThread?
        synchronized(gateLock) {
            interactive = screenInteractive && (powerManager?.isInteractive ?: true)
            visible = engineVisible
            surfaceOk = surfaceValid
            open = !destroyed && engineVisible && interactive && surfaceValid
            transitionToOpen = open && !lastGateOpen
            transitionToClosed = !open && lastGateOpen
            lastGateOpen = open
            motionSource.setActive(open && gyroSensitivity > 0f)
            rt = renderThread
        }

        if (transitionToOpen) {
            if (BuildConfig.DEBUG) {
                experimentTracker?.onEngineGateTransition(
                    open = true,
                    visible = visible,
                    screenInteractive = interactive,
                    surfaceValid = surfaceOk,
                )
            }
            lastKeyguardPollNanos = Long.MIN_VALUE
            displayRotation = displayRotationProvider()
            if (!isPreviewCached) {
                lockSignal?.keyguardLocked(keyguardLockedProvider())
            }
            lockSignal?.visible(true)
            springPhysics.reset()
            scrollSmoother.resetClock()
            session.requestGateOpenCheck()
        } else if (transitionToClosed) {
            if (BuildConfig.DEBUG) {
                experimentTracker?.onEngineGateTransition(
                    open = false,
                    visible = visible,
                    screenInteractive = interactive,
                    surfaceValid = surfaceOk,
                )
            }
            lockSignal?.visible(false)
            if (!interactive && !isPreviewCached) {
                lockSignal?.screenOff()
            }
            springPhysics.reset()
            scrollSmoother.resetClock()
        }
        rt?.setGate(open)
    }

    private fun sampleInputsOnRenderThread(frameTimeNanos: Long): UniformInputs {
        val signal = lockSignal
        if (signal != null) {
            if (!isPreviewCached && signal.needsUnlockPoll) {
                val lastPoll = lastKeyguardPollNanos
                if (lastPoll == Long.MIN_VALUE || (frameTimeNanos - lastPoll) >= KEYGUARD_POLL_INTERVAL_NANOS) {
                    lastKeyguardPollNanos = frameTimeNanos
                    val lockedNow = runCatching { keyguardLockedProvider() }.getOrDefault(false)
                    if (!lockedNow) {
                        signal.keyguardLocked(false)
                    }
                }
            }
            signal.sampleAt(frameTimeNanos, lockScratch)
        } else {
            lockScratch[0] = 1f
            lockScratch[1] = 0f
            lockScratch[2] = 0f
        }
        motionFilter.sampleAt(
            nowNanos = frameTimeNanos,
            sensitivity = gyroSensitivity,
            rotation = displayRotation,
            gyroOut = motionScratch,
            physicsDriveOut = physicsDriveScratch,
        )
        val scroll = scrollSmoother.sampleAt(
            nowNanos = frameTimeNanos,
            enabled = !isPreviewCached && launcherScroll,
        )
        val lockState = lockScratch[0]
        val unlockPulse = lockScratch[1]
        val screenOnTime = lockScratch[2]
        val gyroX = motionScratch[0]
        val gyroY = motionScratch[1]
        if (gyroSensitivity > 0f) {
            springPhysics.sampleDriveAt(
                nowNanos = frameTimeNanos,
                driveX = physicsDriveScratch[0],
                driveY = physicsDriveScratch[1],
                out = physicsScratch,
            )
        } else {
            physicsScratch[0] = 0f
            physicsScratch[1] = 0f
        }
        val physicsX = physicsScratch[0]
        val physicsY = physicsScratch[1]
        val cached = lastSampledInputs
        if (cached.gyroX == gyroX &&
            cached.gyroY == gyroY &&
            cached.scroll == scroll &&
            cached.lockState == lockState &&
            cached.unlockPulse == unlockPulse &&
            cached.screenOnTime == screenOnTime &&
            cached.physicsX == physicsX &&
            cached.physicsY == physicsY
        ) {
            return cached
        }
        val next = UniformInputs(
            gyroX = gyroX,
            gyroY = gyroY,
            scroll = scroll,
            lockState = lockState,
            unlockPulse = unlockPulse,
            screenOnTime = screenOnTime,
            physicsX = physicsX,
            physicsY = physicsY,
        )
        lastSampledInputs = next
        return next
    }

    companion object {
        private const val TAG = "VitroEngine"
        private const val REDRAW_TIMEOUT_MS: Long = 250L
        private const val DETACH_TIMEOUT_MS: Long = 1_000L
        private const val KEYGUARD_POLL_INTERVAL_NANOS: Long = 75_000_000L
    }
}
