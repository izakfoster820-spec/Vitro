package com.izakfoster.vitro.gl

import android.opengl.GLES30
import android.util.Log
import com.izakfoster.vitro.BuildConfig
import com.izakfoster.vitro.pkg.TextureBoundsValidator
import com.izakfoster.vitro.pkg.model.LoadedPackage
import com.izakfoster.vitro.pkg.model.ParamValue
import com.izakfoster.vitro.pkg.model.PostSpec
import com.izakfoster.vitro.signals.UniformInputs
import java.nio.ByteBuffer

/**
 * Single-threaded OpenGL ES 3.0 frame renderer (§1.3, §3.5, §3.7).
 *
 * Owns no threads or EGL context; all methods must be invoked on the thread where the
 * [EglCore] context is current. [init] is idempotent and rebuilds all GL resources from
 * scratch after context loss.
 */
class Renderer {

    sealed interface LoadResult {
        data object Success : LoadResult
        data class Error(val stage: String, val message: String) : LoadResult
    }

    private class LoadedScene(
        val packageId: String,
        val program: SceneProgram,
        val textures: List<UploadedTexture>,
        val defaultPost: PostSpec,
    ) {
        fun release() {
            program.release()
            TextureLoader.deleteAll(textures)
        }
    }

    private var glCaps: GlCaps? = null
    private var safePass: SafePass? = null
    private var hdrTargets: HdrTargets? = null
    private var bloomPass: BloomPass? = null
    private var compositePass: CompositePass? = null
    private var activeScene: LoadedScene? = null
    private var colorSampleTarget: RenderTarget? = null
    private var colorSampleBuffer: ByteBuffer? = null
    private val gpuPassTimer = GpuPassTimer(
        backend = Gles30GpuTimerBackend(::onUpstreamGlErrorBeforeTimer),
    )

    private var surfaceWidth: Int = 0
    private var surfaceHeight: Int = 0

    var isInitialized: Boolean = false
        private set

    var isSafeMode: Boolean = true
        private set

    var lastFrameRenderedScene: Boolean = false
        private set

    var programCompileCount: Int = 0
        private set

    var glErrorCount: Int = 0
        private set

    val activeHdrFormat: HdrFormat
        get() = hdrTargets?.activeFormat ?: glCaps?.hdrFormat ?: HdrFormat.RGBA8

    val sceneWidth: Int
        get() = hdrTargets?.sceneTarget?.width ?: 0

    val sceneHeight: Int
        get() = hdrTargets?.sceneTarget?.height ?: 0

    fun resetGpuTimingStats() {
        gpuPassTimer.resetStats()
    }

    fun gpuTimingSnapshot(): GpuTimingSnapshot = gpuPassTimer.snapshot()

    /**
     * Initializes or re-initializes all engine GL passes for the current context.
     * Idempotent across context-loss recovery (§3.7).
     */
    fun init(caps: GlCaps) {
        release()
        glCaps = caps

        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glDisable(GLES30.GL_STENCIL_TEST)
        GLES30.glDisable(GLES30.GL_BLEND)
        GLES30.glDisable(GLES30.GL_CULL_FACE)
        GLES30.glDisable(GLES30.GL_DITHER)

        safePass = SafePass.create()
        hdrTargets = HdrTargets(caps.hdrFormat)
        bloomPass = BloomPass.create()
        compositePass = CompositePass.create()
        gpuPassTimer.init(caps.gpuTimerQuery)
        isSafeMode = true
        lastFrameRenderedScene = false
        isInitialized = true

        checkGlError("Renderer.init")
    }

    /**
     * Compiles and uploads [pkg] while keeping the previously active scene intact until the
     * swap succeeds, preventing black flashes on package switch or compile errors (§3.8).
     */
    fun loadPackage(
        pkg: LoadedPackage,
        preDecodedTextures: List<DecodedTexture>? = null,
    ): LoadResult {
        if (!isInitialized) {
            return LoadResult.Error("INIT", "Renderer is not initialized")
        }
        val caps = glCaps ?: return LoadResult.Error("INIT", "Missing GlCaps")

        val compiled = when (val res = SceneProgram.compile(pkg.fragSource)) {
            is SceneProgram.Result.Success -> res.sceneProgram
            is SceneProgram.Result.Error -> {
                checkGlError("loadPackage.compileError")
                return LoadResult.Error(res.stage, res.log)
            }
        }

        val uploaded = ArrayList<UploadedTexture>(pkg.textures.size)
        try {
            if (preDecodedTextures != null) {
                for (decoded in preDecodedTextures) {
                    uploaded.add(TextureLoader.upload(decoded))
                }
            } else {
                val maxTexSize = minOf(
                    TextureBoundsValidator.MAX_CONTRACT_TEXTURE_DIMENSION,
                    caps.maxTextureSize,
                )
                for (tex in pkg.textures) {
                    uploaded.add(TextureLoader.loadAndUpload(tex, maxTexSize))
                }
            }
        } catch (t: Throwable) {
            compiled.release()
            TextureLoader.deleteAll(uploaded)
            checkGlError("loadPackage.textureError")
            return LoadResult.Error("TEXTURE", t.message ?: "Texture upload failed")
        }

        val newScene = LoadedScene(
            packageId = pkg.id,
            program = compiled,
            textures = uploaded,
            defaultPost = pkg.post,
        )
        val oldScene = activeScene
        activeScene = newScene
        oldScene?.release()

        programCompileCount++
        isSafeMode = false
        checkGlError("loadPackage.success")
        return LoadResult.Success
    }

    /**
     * Loads the pre-resolved shader path inside [config] without inspecting schema version,
     * Tier selection, or Path selection.
     */
    fun loadResolvedConfig(
        config: ResolvedRenderConfig,
        preDecodedTextures: List<DecodedTexture>? = null,
    ): LoadResult = loadPackage(config.loadedPackage, preDecodedTextures)

    fun enterSafeMode() {
        isSafeMode = true
    }

    fun clearPackage() {
        activeScene?.release()
        activeScene = null
        isSafeMode = true
    }

    fun onSurfaceResized(width: Int, height: Int, tier: TierProfile) {
        onSurfaceResized(width, height, RenderCeilings.fromTier(tier))
    }

    fun onSurfaceResized(width: Int, height: Int, ceilings: RenderCeilings) {
        surfaceWidth = width.coerceAtLeast(0)
        surfaceHeight = height.coerceAtLeast(0)
        if (!isInitialized || surfaceWidth <= 0 || surfaceHeight <= 0) return
        if (!isSafeMode && activeScene != null) {
            hdrTargets?.ensureAllocated(surfaceWidth, surfaceHeight, ceilings)
            checkGlError("onSurfaceResized")
        }
    }

    /**
     * Releases offscreen FBO memory while keeping programs and textures warm (B10).
     * FBOs are lazily reallocated on the next rendered frame.
     */
    fun trimMemory() {
        hdrTargets?.release()
        releaseColorSampleTarget()
        checkGlError("trimMemory")
    }

    fun renderFrame(
        timeSec: Float,
        inputs: UniformInputs,
        paramValues: Map<String, ParamValue>,
        postOverride: PostSpec?,
        config: ResolvedRenderConfig,
        onColorSample: ((rgba: ByteArray, width: Int, height: Int) -> Unit)? = null,
        recordGpuTimingStats: Boolean = true,
    ) {
        renderFrameInternal(
            timeSec = timeSec,
            inputs = inputs,
            paramValues = paramValues,
            postOverride = postOverride,
            ceilings = config.ceilings,
            sceneQuality = config.sceneQuality,
            onColorSample = onColorSample,
            recordGpuTimingStats = recordGpuTimingStats,
        )
    }

    fun renderFrame(
        timeSec: Float,
        inputs: UniformInputs,
        paramValues: Map<String, ParamValue>,
        postOverride: PostSpec?,
        tier: TierProfile,
        onColorSample: ((rgba: ByteArray, width: Int, height: Int) -> Unit)? = null,
        recordGpuTimingStats: Boolean = true,
    ) {
        renderFrameInternal(
            timeSec = timeSec,
            inputs = inputs,
            paramValues = paramValues,
            postOverride = postOverride,
            ceilings = RenderCeilings.fromTier(tier),
            sceneQuality = tier.uQuality,
            onColorSample = onColorSample,
            recordGpuTimingStats = recordGpuTimingStats,
        )
    }

    private fun renderFrameInternal(
        timeSec: Float,
        inputs: UniformInputs,
        paramValues: Map<String, ParamValue>,
        postOverride: PostSpec?,
        ceilings: RenderCeilings,
        sceneQuality: Int,
        onColorSample: ((rgba: ByteArray, width: Int, height: Int) -> Unit)?,
        recordGpuTimingStats: Boolean,
    ) {
        lastFrameRenderedScene = false
        if (!isInitialized || surfaceWidth <= 0 || surfaceHeight <= 0) return

        val scene = activeScene
        val targets = hdrTargets
        val bloom = bloomPass
        val composite = compositePass

        if (isSafeMode || scene == null || targets == null || bloom == null || composite == null) {
            safePass?.draw(surfaceWidth, surfaceHeight)
            checkGlError("renderFrame.safe")
            return
        }

        if (!targets.ensureAllocated(surfaceWidth, surfaceHeight, ceilings)) {
            safePass?.draw(surfaceWidth, surfaceHeight)
            checkGlError("renderFrame.fboFallback")
            return
        }

        val sceneTarget = targets.sceneTarget ?: run {
            safePass?.draw(surfaceWidth, surfaceHeight)
            return
        }
        val post = postOverride ?: scene.defaultPost

        // Non-blocking poll of previously issued GPU timer queries before opening new ones.
        gpuPassTimer.pollCompletedQueries(isSustainedPhase = recordGpuTimingStats)

        // Pass 1: Scene -> HDR target at ceiling-scaled resolution
        val sceneTimed = gpuPassTimer.beginPass(GpuPass.SCENE, recordInStats = recordGpuTimingStats)
        try {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, sceneTarget.fboId)
            GLES30.glViewport(0, 0, sceneTarget.width, sceneTarget.height)
            scene.program.bind(
                timeSec = timeSec,
                sceneWidth = sceneTarget.width,
                sceneHeight = sceneTarget.height,
                inputs = inputs,
                quality = sceneQuality,
                paramValues = paramValues,
                textures = scene.textures,
            )
            GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)

            for (i in scene.textures.indices) {
                val unit = scene.textures[i].slot ?: i
                GLES30.glActiveTexture(GLES30.GL_TEXTURE0 + unit)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
            }
        } finally {
            if (sceneTimed) {
                gpuPassTimer.endPass(GpuPass.SCENE)
            }
        }

        // Passes 2..4: Dual-Kawase bloom (skipped entirely when disabled or intensity == 0)
        val bloomActive = post.bloom.enabled && post.bloom.intensity > 0f && targets.bloomDownTargets.isNotEmpty()
        val bloomTextureId = if (bloomActive) {
            val bloomTimed = gpuPassTimer.beginPass(GpuPass.BLOOM, recordInStats = recordGpuTimingStats)
            try {
                bloom.execute(targets, post.bloom)
            } finally {
                if (bloomTimed) {
                    gpuPassTimer.endPass(GpuPass.BLOOM)
                }
            }
        } else {
            gpuPassTimer.recordPassSkipped(GpuPass.BLOOM, recordInStats = recordGpuTimingStats)
            0
        }

        // Pass 5: Native-resolution composite -> default framebuffer
        val compositeTimed = gpuPassTimer.beginPass(GpuPass.COMPOSITE, recordInStats = recordGpuTimingStats)
        try {
            composite.execute(
                surfaceWidth = surfaceWidth,
                surfaceHeight = surfaceHeight,
                sceneTextureId = sceneTarget.textureId,
                bloomTextureId = bloomTextureId,
                post = post,
            )
        } finally {
            if (compositeTimed) {
                gpuPassTimer.endPass(GpuPass.COMPOSITE)
            }
        }

        lastFrameRenderedScene = true

        if (onColorSample != null) {
            captureColorSample(
                composite = composite,
                sceneTextureId = sceneTarget.textureId,
                bloomTextureId = bloomTextureId,
                post = post,
                onColorSample = onColorSample,
            )
        }

        // Pass 6: Invalidate intermediate FBO attachments (GL_COLOR_ATTACHMENT0 only)
        targets.invalidate(sceneTarget)
        if (bloomTextureId != 0) {
            val finalBloomTarget = targets.bloomUpTargets.firstOrNull()
                ?: targets.bloomDownTargets.firstOrNull()
            if (finalBloomTarget != null) {
                targets.invalidate(finalBloomTarget)
            }
        }
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)

        checkGlError("renderFrame")
    }

    private fun captureColorSample(
        composite: CompositePass,
        sceneTextureId: Int,
        bloomTextureId: Int,
        post: PostSpec,
        onColorSample: (rgba: ByteArray, width: Int, height: Int) -> Unit,
    ) {
        val sampleTarget = ensureColorSampleTarget() ?: return
        composite.execute(
            surfaceWidth = COLOR_SAMPLE_SIZE,
            surfaceHeight = COLOR_SAMPLE_SIZE,
            sceneTextureId = sceneTextureId,
            bloomTextureId = bloomTextureId,
            post = post,
            targetFboId = sampleTarget.fboId,
        )
        val buf = colorSampleBuffer ?: ByteBuffer.allocateDirect(COLOR_SAMPLE_BYTE_COUNT).also {
            colorSampleBuffer = it
        }
        buf.clear()
        GLES30.glReadPixels(
            0,
            0,
            COLOR_SAMPLE_SIZE,
            COLOR_SAMPLE_SIZE,
            GLES30.GL_RGBA,
            GLES30.GL_UNSIGNED_BYTE,
            buf,
        )
        buf.rewind()
        val bytes = ByteArray(COLOR_SAMPLE_BYTE_COUNT)
        buf.get(bytes)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        checkGlError("captureColorSample")
        onColorSample(bytes, COLOR_SAMPLE_SIZE, COLOR_SAMPLE_SIZE)
    }

    private fun ensureColorSampleTarget(): RenderTarget? {
        colorSampleTarget?.let { return it }

        val texIds = IntArray(1)
        val fboIds = IntArray(1)
        GLES30.glGenTextures(1, texIds, 0)
        GLES30.glGenFramebuffers(1, fboIds, 0)
        val texId = texIds[0]
        val fboId = fboIds[0]
        if (texId == 0 || fboId == 0) {
            if (texId != 0) GLES30.glDeleteTextures(1, texIds, 0)
            if (fboId != 0) GLES30.glDeleteFramebuffers(1, fboIds, 0)
            return null
        }

        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texId)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexImage2D(
            GLES30.GL_TEXTURE_2D,
            0,
            GLES30.GL_RGBA8,
            COLOR_SAMPLE_SIZE,
            COLOR_SAMPLE_SIZE,
            0,
            GLES30.GL_RGBA,
            GLES30.GL_UNSIGNED_BYTE,
            null,
        )

        val err = GLES30.glGetError()
        if (err != GLES30.GL_NO_ERROR) {
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
            GLES30.glDeleteFramebuffers(1, fboIds, 0)
            GLES30.glDeleteTextures(1, texIds, 0)
            return null
        }

        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboId)
        GLES30.glFramebufferTexture2D(
            GLES30.GL_FRAMEBUFFER,
            GLES30.GL_COLOR_ATTACHMENT0,
            GLES30.GL_TEXTURE_2D,
            texId,
            0,
        )

        val status = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER)
        if (status != GLES30.GL_FRAMEBUFFER_COMPLETE) {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
            GLES30.glDeleteFramebuffers(1, fboIds, 0)
            GLES30.glDeleteTextures(1, texIds, 0)
            while (GLES30.glGetError() != GLES30.GL_NO_ERROR) {
                // drain probe error
            }
            return null
        }

        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
        return RenderTarget(
            fboId = fboId,
            textureId = texId,
            width = COLOR_SAMPLE_SIZE,
            height = COLOR_SAMPLE_SIZE,
        ).also { colorSampleTarget = it }
    }

    private fun releaseColorSampleTarget() {
        val target = colorSampleTarget ?: return
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
        GLES30.glDeleteFramebuffers(1, intArrayOf(target.fboId), 0)
        GLES30.glDeleteTextures(1, intArrayOf(target.textureId), 0)
        colorSampleTarget = null
    }

    fun release(contextLost: Boolean = false) {
        if (contextLost) {
            gpuPassTimer.onContextLost()
        } else {
            gpuPassTimer.release()
        }
        activeScene?.release()
        activeScene = null
        hdrTargets?.release()
        hdrTargets = null
        releaseColorSampleTarget()
        bloomPass?.release()
        bloomPass = null
        compositePass?.release()
        compositePass = null
        safePass?.release()
        safePass = null
        glCaps = null
        isInitialized = false
        isSafeMode = true
        lastFrameRenderedScene = false
    }

    private fun onUpstreamGlErrorBeforeTimer(errorCode: Int, boundary: String) {
        if (errorCode == GLES30.GL_NO_ERROR) return
        glErrorCount++
        if (BuildConfig.DEBUG) {
            Log.e(TAG, "GL error 0x${errorCode.toString(16)} before timer $boundary")
        }
    }

    private fun checkGlError(tag: String) {
        if (!BuildConfig.DEBUG) return
        var err = GLES30.glGetError()
        while (err != GLES30.GL_NO_ERROR) {
            glErrorCount++
            Log.e(TAG, "GL error 0x${err.toString(16)} at $tag")
            err = GLES30.glGetError()
        }
    }

    companion object {
        private const val TAG = "VitroRenderer"
        const val COLOR_SAMPLE_SIZE: Int = 32
        private const val COLOR_SAMPLE_BYTE_COUNT: Int = COLOR_SAMPLE_SIZE * COLOR_SAMPLE_SIZE * 4

        /**
         * Pure JVM helper projecting the exact frame parameters derived by [Renderer]
         * from a [ResolvedRenderConfig] without inspecting schema version, Tier selection,
         * or Path selection.
         */
        fun planFrame(
            surfaceWidth: Int,
            surfaceHeight: Int,
            config: ResolvedRenderConfig,
            postOverride: PostSpec? = null,
        ): ResolvedFramePlan {
            val sceneSize = config.ceilings.sceneSize(surfaceWidth, surfaceHeight)
            val bloomMipSizes = config.ceilings.bloomMipSizes(sceneSize.width, sceneSize.height)
            return ResolvedFramePlan(
                packageId = config.packageId,
                fragSource = config.loadedPackage.fragSource,
                sceneSize = sceneSize,
                bloomMipSizes = bloomMipSizes,
                fpsCap = config.ceilings.fpsCap,
                sceneQuality = config.sceneQuality,
                post = postOverride ?: config.loadedPackage.post,
            )
        }
    }
}
