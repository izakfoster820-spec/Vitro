package com.izakfoster.vitro.gl

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Message
import android.util.Log
import android.view.Choreographer
import android.view.Display
import android.view.Surface
import com.izakfoster.vitro.BuildConfig
import com.izakfoster.vitro.core.Clock
import com.izakfoster.vitro.core.SystemClock
import com.izakfoster.vitro.debug.Stage23bLifecycleTracker
import com.izakfoster.vitro.pkg.TextureBoundsValidator
import com.izakfoster.vitro.pkg.model.LoadedPackage
import com.izakfoster.vitro.pkg.model.ParamValue
import com.izakfoster.vitro.pkg.model.PostSpec
import com.izakfoster.vitro.signals.ThermalStatus
import com.izakfoster.vitro.signals.UniformInputs
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.Closeable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

enum class RenderState {
    OK,
    SAFE_MODE,
    ERROR,
    FAILED,
}

data class RenderConfig(
    val loadedPackage: LoadedPackage? = null,
    val paramValues: Map<String, ParamValue> = emptyMap(),
    val postOverride: PostSpec? = null,
    val effectiveTier: TierProfile = TierProfile.BALANCED,
    val governorReason: String? = null,
    val configRevision: Long = 0L,
)

data class FrameStats(
    val fps: Float = 0f,
    /** Retained EMA of total frame+swap duration (explicitly EMA; never p50/p95/p99). */
    val frameMs: Float = 0f,
    val tier: TierProfile = TierProfile.BALANCED,
    val governorReason: String? = null,
    val hdrFormat: HdrFormat = HdrFormat.RGBA8,
    val state: RenderState = RenderState.SAFE_MODE,
    val sceneWidth: Int = 0,
    val sceneHeight: Int = 0,
    val glRenderer: String = "",
    val glVendor: String = "",
    val glVersion: String = "",
    val errorMessage: String? = null,
    val contextGeneration: Int = 0,
    val programCompileCount: Int = 0,
    val framesRendered: Long = 0L,
    val glErrorCount: Int = 0,
    val appliedConfigRevision: Long = 0L,
    val activePackageId: String? = null,
    val cpuStats: CpuFrameStatsSnapshot = CpuFrameStatsSnapshot(),
    val gpuStats: GpuTimingSnapshot = GpuTimingSnapshot(),
    val pacingStats: FramePacingSnapshot = FramePacingSnapshot(),
)

/**
 * Source of physical display refresh-rate metadata decoupled from render-thread Choreographer
 * callback deltas so missed vsyncs under GPU/CPU load can never alter target FPS.
 */
interface DisplayRefreshRateSource {
    fun currentRefreshRateHz(): Float?

    fun observe(handler: Handler, onChanged: (Float?) -> Unit): Closeable = Closeable {}
}

/**
 * Lifecycle-safe Android [DisplayManager] adapter querying the target display's physical
 * refresh rate (with fallback to [Display.DEFAULT_DISPLAY]).
 */
class AndroidDisplayRefreshRateSource internal constructor(
    private val displayManager: DisplayManager?,
    private val displayIdProvider: () -> Int,
    private val refreshRateForDisplayId: (Int) -> Float?,
) : DisplayRefreshRateSource {

    constructor(
        displayManager: DisplayManager?,
        displayIdProvider: () -> Int = { Display.DEFAULT_DISPLAY },
    ) : this(
        displayManager = displayManager,
        displayIdProvider = displayIdProvider,
        refreshRateForDisplayId = { id -> displayManager?.getDisplay(id)?.refreshRate },
    )

    override fun currentRefreshRateHz(): Float? {
        val targetId = runCatching { displayIdProvider() }.getOrDefault(Display.DEFAULT_DISPLAY)
        val rate = runCatching {
            refreshRateForDisplayId(targetId)
                ?: if (targetId != Display.DEFAULT_DISPLAY) {
                    refreshRateForDisplayId(Display.DEFAULT_DISPLAY)
                } else {
                    null
                }
        }.getOrNull()
        return rate?.takeIf { it.isFinite() && it > 0f }
    }

    override fun observe(handler: Handler, onChanged: (Float?) -> Unit): Closeable {
        val dm = displayManager ?: return Closeable {}
        val closed = AtomicBoolean(false)
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) {
                if (!closed.get()) onChanged(currentRefreshRateHz())
            }

            override fun onDisplayRemoved(displayId: Int) {
                if (!closed.get()) onChanged(currentRefreshRateHz())
            }

            override fun onDisplayChanged(displayId: Int) {
                if (!closed.get()) onChanged(currentRefreshRateHz())
            }
        }
        val registered = runCatching {
            dm.registerDisplayListener(listener, handler)
            true
        }.getOrDefault(false)
        return Closeable {
            if (closed.compareAndSet(false, true) && registered) {
                try {
                    dm.unregisterDisplayListener(listener)
                } catch (_: Throwable) {
                    // Best-effort cleanup.
                }
            }
        }
    }

    companion object {
        fun fromContext(
            context: Context,
            displayIdProvider: () -> Int = { Display.DEFAULT_DISPLAY },
        ): AndroidDisplayRefreshRateSource {
            val appContext = context.applicationContext ?: context
            val dm = runCatching { appContext.getSystemService(DisplayManager::class.java) }.getOrNull()
            return AndroidDisplayRefreshRateSource(dm, displayIdProvider)
        }
    }
}

/**
 * Dedicated GL render thread owning one [EglCore], one [Renderer], and one [Choreographer] (§3.1).
 *
 * Public API matches Blueprint §3.1 verbatim:
 * - [attachSurface], [resize], [setGate], [applyConfig] (conflated)
 * - [drawFrameBlocking], [detachSurfaceBlocking] (preserves EGLContext via 1x1 pbuffer)
 * - [release], [inputs] (`@Volatile`), [stats] (`StateFlow<FrameStats>`)
 *
 * The render loop catches all [Throwable]s and falls back to Safe mode or [RenderState.FAILED];
 * it never crashes the hosting process (A1, §3.7).
 */
class RenderThread(
    name: String,
    private val caps: GlCapsProvider = DefaultGlCapsProvider,
    private val clock: Clock = SystemClock,
    private val displayRefreshRateSource: DisplayRefreshRateSource? = null,
    private val thermalStatusProvider: (() -> ThermalStatus)? = null,
    internal val experimentTracker: Stage23bLifecycleTracker? = null,
) {
    @Volatile
    var inputs: UniformInputs = UniformInputs.Neutral

    @Volatile
    var inputSampler: ((Long) -> UniformInputs)? = null

    @Volatile
    var onColorSampled: ((rgba: ByteArray, width: Int, height: Int) -> Unit)? = null

    private val _stats = MutableStateFlow(FrameStats())
    val stats: StateFlow<FrameStats> = _stats.asStateFlow()

    private val handlerThread = HandlerThread(name)
    private val handler: Handler
    private val decodeExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "$name-decode").apply { isDaemon = true }
    }

    private val isReleased = AtomicBoolean(false)
    private val detachRequested = AtomicBoolean(false)
    private val pendingConfig = AtomicReference<RenderConfig?>(null)

    // Render-thread-only state
    private val eglCore = EglCore()
    private val renderer = Renderer()
    private val watchdog = FrameWatchdog(clock)
    private val recoveryTracker = ContextRecoveryTracker(clock)
    private val instrumentation = RenderInstrumentationSession(
        onResetGpuStats = renderer::resetGpuTimingStats,
    )

    private var choreographer: Choreographer? = null
    private var displayListenerCloseable: Closeable? = null
    private var hasExplicitDisplayHzOverride: Boolean = false
    private var glCaps: GlCaps? = null
    private var attachedSurface: Surface? = null
    private var surfaceWidth: Int = 0
    private var surfaceHeight: Int = 0
    private var gateOpen: Boolean = false
    private var frameCallbackPosted: Boolean = false

    private var currentConfig: RenderConfig = RenderConfig()
    private var loadedPackage: LoadedPackage? = null
    private var pendingOrLoadedPackage: LoadedPackage? = null
    private var packageLoadGeneration: Long = 0L
    private var renderState: RenderState = RenderState.SAFE_MODE
    private var lastErrorMessage: String? = null
    private var contextGeneration: Int = 0
    private var framesRendered: Long = 0L
    private var appliedConfigRevision: Long = 0L

    // On-demand throttled WallpaperColors sampling state (render-thread-only)
    private var colorSamplePending: Boolean = false
    private var framesUntilColorSample: Int = 0
    private var colorSampleEarliestNanos: Long = 0L
    private var lastColorSampleNanos: Long = Long.MIN_VALUE

    // uTime clock (B6: counts visible seconds; wraps at invisibility >= 3600s, hard wrap 14400s)
    private var visibleTimeSec: Float = 0f
    private var lastTimeTickNanos: Long = 0L

    // Stats telemetry window (~2 Hz)
    private var statsWindowStartNanos: Long = 0L
    private var statsWindowFrames: Int = 0
    private var smoothedFrameMs: Float = 0f
    private var measuredFps: Float = 0f

    private val frameCallback = Choreographer.FrameCallback { frameTimeNanos ->
        frameCallbackPosted = false
        onVsync(frameTimeNanos)
    }

    init {
        handlerThread.start()
        handler = Handler(handlerThread.looper) { msg ->
            handleMessage(msg)
            true
        }
        handler.sendEmptyMessage(MSG_INIT)
    }

    fun attachSurface(surface: Surface, width: Int, height: Int) {
        if (isReleased.get()) return
        detachRequested.set(false)
        handler.sendMessage(
            handler.obtainMessage(MSG_ATTACH_SURFACE, width, height, surface),
        )
    }

    fun resize(width: Int, height: Int) {
        if (isReleased.get()) return
        handler.removeMessages(MSG_RESIZE)
        handler.sendMessage(handler.obtainMessage(MSG_RESIZE, width, height))
    }

    fun setGate(open: Boolean) {
        if (isReleased.get()) return
        handler.sendMessage(handler.obtainMessage(MSG_SET_GATE, if (open) 1 else 0, 0))
    }

    fun applyConfig(config: RenderConfig) {
        if (isReleased.get()) return
        pendingConfig.set(config)
        handler.removeMessages(MSG_APPLY_CONFIG)
        handler.sendEmptyMessage(MSG_APPLY_CONFIG)
    }

    fun setDisplayRefreshRateHz(refreshRateHz: Float) {
        if (isReleased.get()) return
        handler.removeMessages(MSG_DISPLAY_REFRESH_CHANGED)
        handler.sendMessage(handler.obtainMessage(MSG_DISPLAY_REFRESH_CHANGED, refreshRateHz))
    }

    fun refreshDisplayRefreshRate() {
        if (isReleased.get()) return
        handler.removeMessages(MSG_REFRESH_DISPLAY_RATE)
        handler.sendEmptyMessage(MSG_REFRESH_DISPLAY_RATE)
    }

    fun trimMemory() {
        if (isReleased.get()) return
        handler.sendEmptyMessage(MSG_TRIM_MEMORY)
    }

    fun drawFrameBlocking(timeoutMs: Long): Boolean {
        if (isReleased.get()) return false
        if (Thread.currentThread() == handlerThread) {
            return renderAndSwap(advanceTime = false, frameTimeNanos = clock.monotonicNanos())
        }
        val req = DrawBlockingRequest()
        handler.sendMessage(handler.obtainMessage(MSG_DRAW_FRAME_BLOCKING, req))
        return try {
            val completed = req.latch.await(timeoutMs.coerceAtLeast(1L), TimeUnit.MILLISECONDS)
            completed && req.succeeded
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }

    fun detachSurfaceBlocking(timeoutMs: Long = 1000) {
        if (isReleased.get()) return
        detachRequested.set(true)
        if (Thread.currentThread() == handlerThread) {
            handleDetachSurface()
            return
        }
        val latch = CountDownLatch(1)
        handler.sendMessageAtFrontOfQueue(handler.obtainMessage(MSG_DETACH_SURFACE, latch))
        try {
            latch.await(timeoutMs.coerceAtLeast(1L), TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    fun release() {
        if (!isReleased.compareAndSet(false, true)) return
        detachRequested.set(true)
        decodeExecutor.shutdownNow()

        if (Thread.currentThread() == handlerThread) {
            handleRelease()
            handlerThread.quitSafely()
            return
        }

        val latch = CountDownLatch(1)
        val posted = handler.sendMessageAtFrontOfQueue(handler.obtainMessage(MSG_RELEASE, latch))
        if (posted) {
            try {
                latch.await(RELEASE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        handlerThread.quitSafely()
    }

    private fun handleMessage(msg: Message) {
        try {
            when (msg.what) {
                MSG_INIT -> handleInit()
                MSG_ATTACH_SURFACE -> handleAttachSurface(
                    surface = msg.obj as Surface,
                    width = msg.arg1,
                    height = msg.arg2,
                )
                MSG_RESIZE -> handleResize(msg.arg1, msg.arg2)
                MSG_SET_GATE -> handleSetGate(msg.arg1 != 0)
                MSG_APPLY_CONFIG -> handleApplyConfig()
                MSG_TEXTURES_DECODED -> handleTexturesDecoded(msg.obj as DecodedPackagePayload)
                MSG_DRAW_FRAME_BLOCKING -> {
                    val req = msg.obj as DrawBlockingRequest
                    try {
                        req.succeeded = renderAndSwap(
                            advanceTime = false,
                            frameTimeNanos = clock.monotonicNanos(),
                        )
                        publishStats()
                    } finally {
                        req.latch.countDown()
                    }
                }
                MSG_DETACH_SURFACE -> {
                    val latch = msg.obj as CountDownLatch
                    try {
                        handleDetachSurface()
                    } finally {
                        latch.countDown()
                    }
                }
                MSG_TRIM_MEMORY -> {
                    if (eglCore.isInitialized) {
                        renderer.trimMemory()
                    }
                }
                MSG_RELEASE -> {
                    val latch = msg.obj as CountDownLatch
                    try {
                        handleRelease()
                    } finally {
                        latch.countDown()
                    }
                }
                MSG_DISPLAY_REFRESH_CHANGED -> handleDisplayRefreshChanged(
                    reportedHz = msg.obj as? Float,
                    isExplicitOverride = true,
                )
                MSG_REFRESH_DISPLAY_RATE -> {
                    if (!hasExplicitDisplayHzOverride && displayRefreshRateSource != null) {
                        handleDisplayRefreshChanged(
                            reportedHz = displayRefreshRateSource.currentRefreshRateHz(),
                            isExplicitOverride = false,
                        )
                    }
                }
            }
        } catch (t: Throwable) {
            handleUnexpectedError("msg=${msg.what}", t)
        }
    }

    private fun handleInit() {
        if (isReleased.get()) return
        choreographer = Choreographer.getInstance()
        instrumentation.setTier(currentConfig.effectiveTier)
        if (!hasExplicitDisplayHzOverride) {
            instrumentation.updatePhysicalDisplayHz(displayRefreshRateSource?.currentRefreshRateHz())
        }
        try {
            displayListenerCloseable?.close()
        } catch (_: Throwable) {
            // Best-effort cleanup.
        }
        displayListenerCloseable = displayRefreshRateSource?.observe(handler) { hz ->
            if (!hasExplicitDisplayHzOverride) {
                handleDisplayRefreshChanged(hz, isExplicitOverride = false)
            }
        }
        initializeGlContext()
        publishStats()
    }

    private fun handleDisplayRefreshChanged(reportedHz: Float?, isExplicitOverride: Boolean) {
        if (isReleased.get()) return
        if (isExplicitOverride) {
            hasExplicitDisplayHzOverride = true
        }
        if (instrumentation.updatePhysicalDisplayHz(reportedHz)) {
            applySurfaceFrameRateHint(attachedSurface, instrumentation.effectiveTargetFps)
            publishStats()
        }
    }

    private fun initializeGlContext(): Boolean {
        if (!eglCore.init()) {
            renderState = RenderState.FAILED
            lastErrorMessage = "Failed to initialize EGL14 ES 3.0 context"
            return false
        }
        val probed = caps.probe()
        glCaps = probed
        renderer.init(probed)
        contextGeneration++
        return true
    }

    private fun handleAttachSurface(surface: Surface, width: Int, height: Int) {
        if (isReleased.get() || detachRequested.get()) return
        if (!surface.isValid) return

        attachedSurface = surface
        surfaceWidth = width.coerceAtLeast(1)
        surfaceHeight = height.coerceAtLeast(1)

        if (!hasExplicitDisplayHzOverride && displayRefreshRateSource != null) {
            instrumentation.updatePhysicalDisplayHz(displayRefreshRateSource.currentRefreshRateHz())
        }

        if (!eglCore.isInitialized && !initializeGlContext()) {
            instrumentation.onInvalidatingStateTransition()
            publishStats()
            return
        }

        if (!eglCore.createWindowSurface(surface)) {
            renderState = RenderState.ERROR
            lastErrorMessage = "Failed to create EGL window surface"
            instrumentation.onInvalidatingStateTransition()
            publishStats()
            return
        }

        instrumentation.onSurfaceAttached(
            surfaceIdentity = System.identityHashCode(surface),
            width = surfaceWidth,
            height = surfaceHeight,
        )
        if (BuildConfig.DEBUG) {
            experimentTracker?.onSurfaceAttached(
                width = surfaceWidth,
                height = surfaceHeight,
                gateOpen = gateOpen,
                renderState = renderState,
                packageId = loadedPackage?.id ?: currentConfig.loadedPackage?.id,
            )
            syncRenderActive("SURFACE_ATTACH")
        }
        renderer.onSurfaceResized(surfaceWidth, surfaceHeight, currentConfig.effectiveTier)
        applySurfaceFrameRateHint(surface, instrumentation.effectiveTargetFps)

        if (gateOpen && renderState != RenderState.FAILED) {
            instrumentation.resetPresentCadence()
            renderAndSwap(advanceTime = false, frameTimeNanos = clock.monotonicNanos())
            scheduleNextVsync()
        }
        publishStats()
    }

    private fun handleResize(width: Int, height: Int) {
        if (isReleased.get()) return
        val nextWidth = width.coerceAtLeast(0)
        val nextHeight = height.coerceAtLeast(0)
        val dimensionsChanged = instrumentation.onSurfaceResized(nextWidth, nextHeight)
        surfaceWidth = nextWidth
        surfaceHeight = nextHeight
        if (eglCore.isInitialized && surfaceWidth > 0 && surfaceHeight > 0) {
            renderer.onSurfaceResized(surfaceWidth, surfaceHeight, currentConfig.effectiveTier)
            publishStats()
        } else if (dimensionsChanged) {
            publishStats()
        }
    }

    private fun handleSetGate(open: Boolean) {
        if (isReleased.get()) return
        if (open == gateOpen) return
        gateOpen = open

        if (BuildConfig.DEBUG) {
            experimentTracker?.onRenderThreadGateTransition(
                open = open,
                hasSurface = eglCore.hasWindowSurface,
                renderState = renderState,
                packageId = loadedPackage?.id ?: currentConfig.loadedPackage?.id,
                tier = currentConfig.effectiveTier,
            )
            syncRenderActive(if (open) "GATE_OPEN" else "GATE_CLOSE")
        }

        if (open) {
            // B6: wrap uTime only at an invisibility boundary once >= 3600 s.
            visibleTimeSec = wrapVisibleTimeOnGateOpen(visibleTimeSec)
            lastTimeTickNanos = 0L
            statsWindowStartNanos = clock.monotonicNanos()
            statsWindowFrames = 0
            watchdog.onGateOpened()
            if (!hasExplicitDisplayHzOverride && displayRefreshRateSource != null) {
                instrumentation.updatePhysicalDisplayHz(displayRefreshRateSource.currentRefreshRateHz())
            }
            instrumentation.resetPresentCadence()
            instrumentation.resetStats()

            if (eglCore.hasWindowSurface && !detachRequested.get() && renderState != RenderState.FAILED) {
                applySurfaceFrameRateHint(attachedSurface, instrumentation.effectiveTargetFps)
                // §3.6: first frame on gate-open draws immediately with fresh inputs.
                renderAndSwap(advanceTime = false, frameTimeNanos = clock.monotonicNanos())
                scheduleNextVsync()
            }
        } else {
            cancelVsync()
            watchdog.onGateClosed()
            instrumentation.resetPresentCadence()
            instrumentation.resetStats()
            lastTimeTickNanos = 0L
        }
        publishStats()
    }

    private fun handleApplyConfig() {
        val cfg = pendingConfig.getAndSet(null) ?: return
        val prevConfig = currentConfig
        val prevTier = prevConfig.effectiveTier
        currentConfig = cfg

        if (cfg.effectiveTier != prevTier) {
            instrumentation.setTier(cfg.effectiveTier)
            applySurfaceFrameRateHint(attachedSurface, instrumentation.effectiveTargetFps)
            watchdog.reset()
            if (eglCore.isInitialized && surfaceWidth > 0 && surfaceHeight > 0) {
                renderer.onSurfaceResized(surfaceWidth, surfaceHeight, cfg.effectiveTier)
            }
        }

        val targetPkg = cfg.loadedPackage
        if (targetPkg == null) {
            packageLoadGeneration++
            loadedPackage = null
            pendingOrLoadedPackage = null
            colorSamplePending = false
            if (eglCore.isInitialized) {
                renderer.clearPackage()
            }
            renderState = RenderState.SAFE_MODE
            lastErrorMessage = null
            appliedConfigRevision = cfg.configRevision
            instrumentation.onInvalidatingStateTransition()
            publishStats()
            return
        }

        if (targetPkg != pendingOrLoadedPackage) {
            pendingOrLoadedPackage = targetPkg
            val gen = ++packageLoadGeneration
            if (targetPkg.textures.isEmpty()) {
                loadPackageOnGlThread(targetPkg, preDecoded = null)
                appliedConfigRevision = cfg.configRevision
            } else {
                val maxTexSize = minOf(
                    TextureBoundsValidator.MAX_CONTRACT_TEXTURE_DIMENSION,
                    glCaps?.maxTextureSize ?: TextureBoundsValidator.MAX_CONTRACT_TEXTURE_DIMENSION,
                )
                decodeExecutor.execute {
                    try {
                        val decoded = targetPkg.textures.map { tex ->
                            TextureLoader.decode(tex, maxTexSize)
                        }
                        if (!isReleased.get()) {
                            handler.sendMessage(
                                handler.obtainMessage(
                                    MSG_TEXTURES_DECODED,
                                    DecodedPackagePayload(gen, cfg.configRevision, targetPkg, decoded, null),
                                ),
                            )
                        }
                    } catch (t: Throwable) {
                        if (!isReleased.get()) {
                            handler.sendMessage(
                                handler.obtainMessage(
                                    MSG_TEXTURES_DECODED,
                                    DecodedPackagePayload(
                                        gen,
                                        cfg.configRevision,
                                        targetPkg,
                                        null,
                                        t.message ?: "Texture decode failed",
                                    ),
                                ),
                            )
                        }
                    }
                }
            }
        } else {
            if (targetPkg == loadedPackage && renderState == RenderState.ERROR) {
                renderState = RenderState.OK
                lastErrorMessage = null
                instrumentation.resetStats()
            }
            val loaded = loadedPackage
            if (loaded != null) {
                val effectivePost = cfg.postOverride ?: loaded.post
                instrumentation.onBloomStateApplied(isBloomActive(effectivePost))
            }
            if (cfg.paramValues != prevConfig.paramValues || cfg.postOverride != prevConfig.postOverride) {
                val now = clock.monotonicNanos()
                colorSamplePending = true
                framesUntilColorSample = 0
                colorSampleEarliestNanos = if (lastColorSampleNanos == Long.MIN_VALUE) {
                    now
                } else {
                    maxOf(now, lastColorSampleNanos + COLOR_SAMPLE_THROTTLE_NANOS)
                }
            }
            appliedConfigRevision = cfg.configRevision
        }
        publishStats()
    }

    private fun handleTexturesDecoded(payload: DecodedPackagePayload) {
        if (isReleased.get() || payload.generation != packageLoadGeneration) return
        if (payload.error != null) {
            pendingOrLoadedPackage = loadedPackage
            renderState = RenderState.ERROR
            lastErrorMessage = payload.error
            appliedConfigRevision = payload.configRevision
            instrumentation.onInvalidatingStateTransition()
            publishStats()
            return
        }
        loadPackageOnGlThread(payload.pkg, payload.decoded)
        appliedConfigRevision = payload.configRevision
        publishStats()
    }

    private fun loadPackageOnGlThread(pkg: LoadedPackage, preDecoded: List<DecodedTexture>?) {
        if (!eglCore.isInitialized && !initializeGlContext()) {
            instrumentation.onInvalidatingStateTransition()
            return
        }
        val compileContext = if (BuildConfig.DEBUG) {
            experimentTracker?.nextCompileContext(
                packageId = pkg.id,
                contextGeneration = contextGeneration,
                gateOpen = gateOpen,
            )
        } else {
            null
        }
        when (val result = renderer.loadPackage(pkg, preDecoded, compileContext)) {
            is Renderer.LoadResult.Success -> {
                loadedPackage = pkg
                pendingOrLoadedPackage = pkg
                renderState = RenderState.OK
                lastErrorMessage = null
                watchdog.reset()
                val effectivePost = currentConfig.postOverride ?: pkg.post
                instrumentation.onPackageActivated(isBloomActive(effectivePost))
                colorSamplePending = true
                framesUntilColorSample = INITIAL_COLOR_SAMPLE_DELAY_FRAMES
                colorSampleEarliestNanos = 0L
                if (surfaceWidth > 0 && surfaceHeight > 0) {
                    renderer.onSurfaceResized(surfaceWidth, surfaceHeight, currentConfig.effectiveTier)
                }
            }
            is Renderer.LoadResult.Error -> {
                pendingOrLoadedPackage = loadedPackage
                renderState = RenderState.ERROR
                lastErrorMessage = "${result.stage}: ${result.message}"
                instrumentation.onInvalidatingStateTransition()
            }
        }
    }

    private fun handleDetachSurface() {
        cancelVsync()
        instrumentation.onSurfaceDetached()
        eglCore.destroyWindowSurface()
        attachedSurface = null
        detachRequested.set(false)
        if (BuildConfig.DEBUG) {
            experimentTracker?.onSurfaceDetached(
                reason = "SURFACE_DETACH",
                gateOpen = gateOpen,
                renderState = renderState,
                packageId = loadedPackage?.id ?: currentConfig.loadedPackage?.id,
            )
            syncRenderActive("SURFACE_DETACH")
        }
    }

    private fun handleRelease() {
        cancelVsync()
        if (BuildConfig.DEBUG) {
            experimentTracker?.onRenderThreadReleased(
                framesRendered = framesRendered,
                gateOpen = gateOpen,
                renderState = renderState,
                tier = currentConfig.effectiveTier,
                packageId = loadedPackage?.id ?: currentConfig.loadedPackage?.id,
            )
        }
        try {
            displayListenerCloseable?.close()
        } catch (_: Throwable) {
            // Best-effort cleanup.
        }
        displayListenerCloseable = null
        attachedSurface = null
        loadedPackage = null
        pendingOrLoadedPackage = null
        colorSamplePending = false
        renderer.release()
        eglCore.release()
        choreographer = null
    }

    private fun onVsync(frameTimeNanos: Long) {
        if (!gateOpen || !eglCore.hasWindowSurface || detachRequested.get() || isReleased.get()) {
            return
        }
        if (renderState == RenderState.FAILED) {
            return
        }

        scheduleNextVsync()

        if (!instrumentation.shouldDrawOnVsync(frameTimeNanos)) return

        val presented = renderAndSwap(advanceTime = true, frameTimeNanos = frameTimeNanos)
        if (presented) {
            instrumentation.markVsyncPresented(frameTimeNanos)
        }
    }

    private fun renderAndSwap(advanceTime: Boolean, frameTimeNanos: Long): Boolean {
        if (isReleased.get() || detachRequested.get()) return false
        if (!eglCore.isInitialized || !eglCore.hasWindowSurface) return false
        if (surfaceWidth <= 0 || surfaceHeight <= 0) return false
        if (renderState == RenderState.FAILED) return false

        val cpuStartNanos = clock.monotonicNanos()
        if (advanceTime) {
            if (lastTimeTickNanos != 0L) {
                val dtSec = (frameTimeNanos - lastTimeTickNanos) / 1_000_000_000.0
                visibleTimeSec = advanceVisibleTime(visibleTimeSec, dtSec)
            }
            lastTimeTickNanos = frameTimeNanos
        }

        try {
            if (!eglCore.makeWindowCurrent()) {
                if (advanceTime && gateOpen) {
                    instrumentation.cpuTracker.recordInvalidFrame()
                    instrumentation.pacingTracker.onDiscontinuity()
                }
                return handleSwapFailure(SwapResult.SURFACE_LOST)
            }
            val frameInputs = inputSampler?.invoke(frameTimeNanos)?.also { inputs = it } ?: inputs
            val sampleCallback = onColorSampled
            val shouldSampleColors = if (sampleCallback != null && colorSamplePending && !renderer.isSafeMode) {
                if (framesUntilColorSample > 0) {
                    framesUntilColorSample--
                    false
                } else {
                    cpuStartNanos >= colorSampleEarliestNanos
                }
            } else {
                false
            }
            val recordSustainedGpu =
                advanceTime &&
                    gateOpen &&
                    renderState == RenderState.OK &&
                    !shouldSampleColors &&
                    instrumentation.cpuTracker.isWarmupComplete
            renderer.renderFrame(
                timeSec = visibleTimeSec,
                inputs = frameInputs,
                paramValues = currentConfig.paramValues,
                postOverride = currentConfig.postOverride,
                tier = currentConfig.effectiveTier,
                onColorSample = if (shouldSampleColors && sampleCallback != null) {
                    { rgba, w, h ->
                        colorSamplePending = false
                        lastColorSampleNanos = cpuStartNanos
                        runCatching {
                            sampleCallback(rgba, w, h)
                        }.onFailure { t ->
                            Log.e(TAG, "Color sample callback failed", t)
                        }
                    }
                } else {
                    null
                },
                recordGpuTimingStats = recordSustainedGpu,
            )
            // Measure CPU rendering work strictly before eglSwapBuffers() blocking.
            val swapStartNanos = clock.monotonicNanos()
            val cpuWorkNanos = swapStartNanos - cpuStartNanos
            return when (val swap = eglCore.swapBuffers()) {
                SwapResult.OK -> {
                    val swapEndNanos = clock.monotonicNanos()
                    val swapDurationNanos = swapEndNanos - swapStartNanos
                    val totalFrameNanos = swapEndNanos - cpuStartNanos
                    val isValidSustainedCandidate =
                        advanceTime &&
                            gateOpen &&
                            renderState == RenderState.OK &&
                            renderer.lastFrameRenderedScene &&
                            !shouldSampleColors
                    onFramePresented(
                        endNanos = swapEndNanos,
                        cpuWorkNanos = cpuWorkNanos,
                        swapDurationNanos = swapDurationNanos,
                        totalFrameNanos = totalFrameNanos,
                        isVsyncFrame = advanceTime && gateOpen,
                        isValidSustainedCandidate = isValidSustainedCandidate,
                    )
                    true
                }
                else -> {
                    if (advanceTime && gateOpen) {
                        instrumentation.cpuTracker.recordInvalidFrame()
                        instrumentation.pacingTracker.onDiscontinuity()
                    }
                    handleSwapFailure(swap)
                }
            }
        } catch (t: Throwable) {
            if (advanceTime && gateOpen) {
                instrumentation.cpuTracker.recordInvalidFrame()
                instrumentation.pacingTracker.onDiscontinuity()
            }
            handleUnexpectedError("renderAndSwap", t)
            return false
        }
    }

    private fun onFramePresented(
        endNanos: Long,
        cpuWorkNanos: Long,
        swapDurationNanos: Long,
        totalFrameNanos: Long,
        isVsyncFrame: Boolean,
        isValidSustainedCandidate: Boolean,
    ) {
        val frameDurationMs = (totalFrameNanos / 1_000_000.0).toFloat()
        smoothedFrameMs = if (framesRendered == 0L) {
            frameDurationMs
        } else {
            smoothedFrameMs * 0.8f + frameDurationMs * 0.2f
        }
        framesRendered++

        if (isValidSustainedCandidate) {
            val wasWarmupComplete = instrumentation.cpuTracker.isWarmupComplete
            val accepted = instrumentation.cpuTracker.recordValidFrame(
                cpuWorkNanos = cpuWorkNanos,
                totalFrameNanos = totalFrameNanos,
                frameTimestampNanos = endNanos,
            )
            if (accepted) {
                instrumentation.pacingTracker.recordPresentedFrame(
                    timestampNanos = endNanos,
                    swapDurationNanos = swapDurationNanos,
                    includeInSustainedWindow = wasWarmupComplete,
                )
            } else {
                instrumentation.pacingTracker.onDiscontinuity()
            }
        } else if (isVsyncFrame) {
            instrumentation.cpuTracker.recordInvalidFrame()
            instrumentation.pacingTracker.onDiscontinuity()
        }

        if (!renderer.isSafeMode && watchdog.recordPresentedFrame(currentConfig.effectiveTier)) {
            renderer.enterSafeMode()
            renderState = RenderState.SAFE_MODE
            lastErrorMessage = "TOO_HEAVY"
            instrumentation.onInvalidatingStateTransition()
            publishStats()
        }

        if (statsWindowStartNanos == 0L) {
            statsWindowStartNanos = endNanos
        }
        statsWindowFrames++
        val windowElapsed = endNanos - statsWindowStartNanos
        if (windowElapsed >= STATS_PUBLISH_INTERVAL_NANOS) {
            measuredFps = (statsWindowFrames.toDouble() * 1_000_000_000.0 / windowElapsed.toDouble()).toFloat()
            statsWindowStartNanos = endNanos
            statsWindowFrames = 0
            publishStats()
        }
    }

    private fun handleSwapFailure(result: SwapResult): Boolean {
        return when (result) {
            SwapResult.SURFACE_LOST -> {
                instrumentation.pacingTracker.onDiscontinuity()
                val surface = attachedSurface
                if (surface != null && surface.isValid) {
                    eglCore.createWindowSurface(surface)
                    renderer.onSurfaceResized(surfaceWidth, surfaceHeight, currentConfig.effectiveTier)
                }
                false
            }
            SwapResult.CONTEXT_LOST -> {
                recoverFromContextLoss()
                false
            }
            SwapResult.ERROR -> {
                instrumentation.pacingTracker.onDiscontinuity()
                false
            }
            SwapResult.OK -> false
        }
    }

    private fun recoverFromContextLoss() {
        val withinBudget = recoveryTracker.recordRebuildAndShouldRetry()
        val pkgToRestore = loadedPackage
        instrumentation.onInvalidatingStateTransition()
        renderer.release(contextLost = true)
        eglCore.release()
        loadedPackage = null
        pendingOrLoadedPackage = null

        if (!initializeGlContext()) {
            cancelVsync()
            renderState = RenderState.FAILED
            lastErrorMessage = "EGL context rebuild failed"
            if (BuildConfig.DEBUG) {
                syncRenderActive("RENDER_FAILED")
            }
            publishStats()
            return
        }

        val surface = attachedSurface
        if (surface != null && surface.isValid) {
            if (!eglCore.createWindowSurface(surface)) {
                cancelVsync()
                renderState = RenderState.FAILED
                lastErrorMessage = "Window surface rebuild failed"
                if (BuildConfig.DEBUG) {
                    syncRenderActive("RENDER_FAILED")
                }
                publishStats()
                return
            }
            renderer.onSurfaceResized(surfaceWidth, surfaceHeight, currentConfig.effectiveTier)
        }

        if (!withinBudget) {
            renderer.enterSafeMode()
            renderState = RenderState.SAFE_MODE
            lastErrorMessage = "CONTEXT_LOSS_BUDGET_EXCEEDED"
            publishStats()
            return
        }

        if (pkgToRestore != null) {
            loadPackageOnGlThread(pkgToRestore, preDecoded = null)
        } else {
            renderState = RenderState.SAFE_MODE
        }
        publishStats()
    }

    private fun handleUnexpectedError(where: String, t: Throwable) {
        Log.e(TAG, "Unexpected render thread error at $where", t)
        if (!renderer.isSafeMode && eglCore.isInitialized) {
            renderer.enterSafeMode()
            renderState = RenderState.SAFE_MODE
            lastErrorMessage = t.message ?: t::class.java.simpleName
        } else {
            cancelVsync()
            renderState = RenderState.FAILED
            lastErrorMessage = t.message ?: t::class.java.simpleName
            if (BuildConfig.DEBUG) {
                syncRenderActive("RENDER_FAILED")
            }
        }
        instrumentation.onInvalidatingStateTransition()
        publishStats()
    }

    private fun scheduleNextVsync() {
        if (!frameCallbackPosted && gateOpen && !detachRequested.get() && !isReleased.get()) {
            choreographer?.postFrameCallback(frameCallback)
            frameCallbackPosted = true
        }
    }

    private fun cancelVsync() {
        if (frameCallbackPosted) {
            choreographer?.removeFrameCallback(frameCallback)
            frameCallbackPosted = false
        }
    }

    private fun applySurfaceFrameRateHint(surface: Surface?, fps: Float) {
        if (surface == null || !surface.isValid) return
        try {
            surface.setFrameRate(fps, Surface.FRAME_RATE_COMPATIBILITY_DEFAULT)
        } catch (_: Throwable) {
            // Hint only (§3.6); offscreen/test surfaces may not support setFrameRate.
        }
    }

    private fun isRenderActiveNow(): Boolean =
        gateOpen && eglCore.hasWindowSurface && !detachRequested.get() && !isReleased.get() &&
            renderState != RenderState.FAILED

    private fun syncRenderActive(reason: String) {
        experimentTracker?.updateRenderActive(
            active = isRenderActiveNow(),
            framesRendered = framesRendered,
            reason = reason,
            gateOpen = gateOpen,
            hasSurface = eglCore.hasWindowSurface,
            renderState = renderState,
            tier = currentConfig.effectiveTier,
            packageId = loadedPackage?.id ?: currentConfig.loadedPackage?.id,
        )
    }

    private fun publishStats() {
        val cpuSnap = instrumentation.cpuTracker.snapshot()
        val pacingSnap = instrumentation.pacingTracker.snapshot(
            isSustainedReady = cpuSnap.phase == MeasurementPhase.SUSTAINED_MEASUREMENT,
        )
        val gpuSnap = renderer.gpuTimingSnapshot()
        val snapshot = FrameStats(
            fps = measuredFps,
            frameMs = smoothedFrameMs,
            tier = currentConfig.effectiveTier,
            governorReason = currentConfig.governorReason,
            hdrFormat = renderer.activeHdrFormat,
            state = renderState,
            sceneWidth = renderer.sceneWidth,
            sceneHeight = renderer.sceneHeight,
            glRenderer = glCaps?.renderer.orEmpty(),
            glVendor = glCaps?.vendor.orEmpty(),
            glVersion = glCaps?.glVersion.orEmpty(),
            errorMessage = lastErrorMessage,
            contextGeneration = contextGeneration,
            programCompileCount = renderer.programCompileCount,
            framesRendered = framesRendered,
            glErrorCount = renderer.glErrorCount,
            appliedConfigRevision = appliedConfigRevision,
            activePackageId = loadedPackage?.id,
            cpuStats = cpuSnap,
            gpuStats = gpuSnap,
            pacingStats = pacingSnap,
        )
        _stats.value = snapshot
        if (BuildConfig.DEBUG) {
            experimentTracker?.maybeEmitPeriodicSnapshot(
                stats = snapshot,
                thermalStatus = thermalStatusProvider?.invoke() ?: ThermalStatus.UNAVAILABLE,
                gateOpen = gateOpen,
                hasSurface = eglCore.hasWindowSurface,
                renderActive = isRenderActiveNow(),
            )
        }
    }

    private fun isBloomActive(post: PostSpec): Boolean =
        post.bloom.enabled && post.bloom.intensity > 0f

    private class DrawBlockingRequest {
        val latch = CountDownLatch(1)
        @Volatile
        var succeeded: Boolean = false
    }

    private class DecodedPackagePayload(
        val generation: Long,
        val configRevision: Long,
        val pkg: LoadedPackage,
        val decoded: List<DecodedTexture>?,
        val error: String?,
    )

    companion object {
        private const val TAG = "VitroRenderThread"

        private const val MSG_INIT = 1
        private const val MSG_ATTACH_SURFACE = 2
        private const val MSG_RESIZE = 3
        private const val MSG_SET_GATE = 4
        private const val MSG_APPLY_CONFIG = 5
        private const val MSG_TEXTURES_DECODED = 6
        private const val MSG_DRAW_FRAME_BLOCKING = 7
        private const val MSG_DETACH_SURFACE = 8
        private const val MSG_TRIM_MEMORY = 9
        private const val MSG_RELEASE = 10
        private const val MSG_DISPLAY_REFRESH_CHANGED = 11
        private const val MSG_REFRESH_DISPLAY_RATE = 12

        private const val STATS_PUBLISH_INTERVAL_NANOS = 500_000_000L
        private const val INITIAL_COLOR_SAMPLE_DELAY_FRAMES = 1
        private const val COLOR_SAMPLE_THROTTLE_NANOS = 1_000_000_000L

        private const val SOFT_WRAP_TIME_SEC = 3_600f
        private const val HARD_WRAP_TIME_SEC = 14_400f
        private const val MAX_FRAME_DT_SEC = 0.25
        private const val RELEASE_TIMEOUT_MS = 1_000L

        internal fun wrapVisibleTimeOnGateOpen(currentSec: Float): Float {
            return if (currentSec >= SOFT_WRAP_TIME_SEC) 0f else currentSec
        }

        internal fun advanceVisibleTime(currentSec: Float, dtSec: Double): Float {
            val clamped = dtSec.coerceIn(0.0, MAX_FRAME_DT_SEC)
            var next = currentSec + clamped.toFloat()
            if (next >= HARD_WRAP_TIME_SEC) {
                next %= HARD_WRAP_TIME_SEC
            }
            return next
        }
    }
}
