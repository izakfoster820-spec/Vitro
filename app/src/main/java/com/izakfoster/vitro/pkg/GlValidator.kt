package com.izakfoster.vitro.pkg

import android.graphics.Bitmap
import android.opengl.EGL14
import android.opengl.GLES30
import androidx.core.graphics.createBitmap
import com.izakfoster.vitro.core.AtomicFile
import com.izakfoster.vitro.core.Clock
import com.izakfoster.vitro.core.SystemClock
import com.izakfoster.vitro.data.ValueResolver
import com.izakfoster.vitro.gl.DecodedTexture
import com.izakfoster.vitro.gl.EglCore
import com.izakfoster.vitro.gl.GlCaps
import com.izakfoster.vitro.gl.Renderer
import com.izakfoster.vitro.gl.ShaderCompileResult
import com.izakfoster.vitro.gl.ShaderProgram
import com.izakfoster.vitro.gl.ShaderStage
import com.izakfoster.vitro.gl.TextureLoader
import com.izakfoster.vitro.gl.TierProfile
import com.izakfoster.vitro.pkg.model.ImportError
import com.izakfoster.vitro.pkg.model.ImportWarning
import com.izakfoster.vitro.pkg.model.LoadedPackage
import com.izakfoster.vitro.pkg.model.LoadedTexture
import com.izakfoster.vitro.pkg.model.Manifest
import com.izakfoster.vitro.pkg.model.SourceExcerpt
import com.izakfoster.vitro.pkg.model.Stage
import com.izakfoster.vitro.signals.UniformInputs
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference

/**
 * Injectable timing budget for [GlValidator]'s trial render (§2.5, Guardrail #3).
 *
 * Defaults match hardware thresholds (median > 100 ms -> `W711`, single frame > 1000 ms -> `E712`).
 * When [autoRelaxForSoftwareRenderer] is true and `GlCaps.isSoftwareRenderer` matches SwiftShader /
 * Android Emulator / llvmpipe, thresholds are automatically relaxed so CI never flakes while
 * tests can still pass an explicit strict budget to deterministically trigger `E712`.
 */
data class TrialBudget(
    val warnMedianMs: Double = DEFAULT_WARN_MEDIAN_MS,
    val maxSingleFrameMs: Double = DEFAULT_MAX_SINGLE_FRAME_MS,
    val softwareRendererMultiplier: Double = DEFAULT_SOFTWARE_MULTIPLIER,
    val autoRelaxForSoftwareRenderer: Boolean = true,
    val frameCount: Int = DEFAULT_FRAME_COUNT,
) {
    fun effectiveWarnMedianMs(isSoftwareRenderer: Boolean): Double =
        if (autoRelaxForSoftwareRenderer && isSoftwareRenderer) {
            warnMedianMs * softwareRendererMultiplier
        } else {
            warnMedianMs
        }

    fun effectiveMaxSingleFrameMs(isSoftwareRenderer: Boolean): Double =
        if (autoRelaxForSoftwareRenderer && isSoftwareRenderer) {
            maxSingleFrameMs * softwareRendererMultiplier
        } else {
            maxSingleFrameMs
        }

    companion object {
        const val DEFAULT_WARN_MEDIAN_MS: Double = 100.0
        const val DEFAULT_MAX_SINGLE_FRAME_MS: Double = 1000.0
        const val DEFAULT_SOFTWARE_MULTIPLIER: Double = 5.0
        const val DEFAULT_FRAME_COUNT: Int = 12
    }
}

/**
 * Dedicated-thread OpenGL ES 3.0 validator & `preview.webp` generator (§2.3, §2.5, Guardrails #2–#3).
 *
 * Runs on its own off-screen pbuffer context in the UI process (never on the caller thread,
 * never in `:wallpaper`):
 * 1. Compiles and links the target fragment shader (`E401` / `E402` with parsed vendor line + excerpt)
 * 2. Verifies `glGetFragDataLocation(programId, "fragColor") == 0` (`E504`)
 * 3. Reflects active uniforms (`E501` / `E502` / `E503` / `W510`)
 * 4. Enforces texture header bounds & 96 MB budget (`E601` / `E602` / `E603`) + unpremultiplied decode
 * 5. Runs a 64x64 warm-up frame + 12-frame trial render at fixed `360x640` through Strike 1's
 *    real HDR + Bloom + Composite [Renderer] (`W711` / `E712`)
 * 6. If `preview.webp` is absent, reads back the post-processed composite frame, vertically flips
 *    rows from OpenGL bottom-left to Bitmap top-left, and encodes `WEBP_LOSSY` into [stagingDir].
 */
class GlValidator(
    private val trialBudget: TrialBudget = TrialBudget(),
    private val clock: Clock = SystemClock,
) : ShaderValidator {

    @Volatile
    var lastGlRenderer: String? = null
        private set

    override fun validate(
        manifest: Manifest,
        fragSource: String,
        stagingDir: File,
    ): ShaderValidationOutcome = validate(manifest, fragSource, stagingDir, shaderFileName = "scene.frag")

    override fun validate(
        manifest: Manifest,
        fragSource: String,
        stagingDir: File,
        shaderFileName: String,
    ): ShaderValidationOutcome {
        val outcomeRef = AtomicReference<ShaderValidationOutcome>()
        val errorRef = AtomicReference<Throwable>()

        val worker = Thread(
            {
                try {
                    outcomeRef.set(validateOnDedicatedGlThread(manifest, fragSource, stagingDir, shaderFileName))
                } catch (t: Throwable) {
                    errorRef.set(t)
                }
            },
            "VitroGlValidator",
        )
        worker.start()
        try {
            worker.join()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            return ShaderValidationOutcome.Invalid(
                ImportError(
                    code = "E702",
                    stage = Stage.TRIAL,
                    message = "GL validation was interrupted.",
                    rawLog = e.message,
                ),
            )
        }

        errorRef.get()?.let { thrown ->
            return ShaderValidationOutcome.Invalid(
                ImportError(
                    code = "E702",
                    stage = Stage.TRIAL,
                    message = "Unexpected GL validation error: ${thrown.message ?: thrown.javaClass.simpleName}.",
                    rawLog = thrown.stackTraceToString(),
                ),
            )
        }

        return outcomeRef.get() ?: ShaderValidationOutcome.Invalid(
            ImportError(
                code = "E702",
                stage = Stage.TRIAL,
                message = "GL validation did not produce a result.",
            ),
        )
    }

    private fun validateOnDedicatedGlThread(
        manifest: Manifest,
        fragSource: String,
        stagingDir: File,
        shaderFileName: String,
    ): ShaderValidationOutcome {
        val egl = EglCore()
        if (!egl.init()) {
            return ShaderValidationOutcome.Invalid(
                ImportError(
                    code = "E702",
                    stage = Stage.TRIAL,
                    message = "Unable to initialize OpenGL ES 3.0 validation context.",
                ),
            )
        }

        try {
            val caps = GlCaps.queryCurrentContext()
            lastGlRenderer = caps.renderer

            // 1. Compile and link against the fixed fullscreen-triangle vertex shader
            val program = when (val res = ShaderProgram.compile(fragSource)) {
                is ShaderCompileResult.Success -> res.program
                is ShaderCompileResult.CompileError -> {
                    val parsed = GlslLogParser.parse(res.log)
                    val stagePrefix = if (res.stage == ShaderStage.FRAGMENT) "Fragment" else "Vertex"
                    return ShaderValidationOutcome.Invalid(
                        ImportError(
                            code = "E401",
                            stage = Stage.COMPILE,
                            message = parsed.summary ?: "$stagePrefix shader compilation failed.",
                            file = shaderFileName,
                            line = parsed.line,
                            column = parsed.column,
                            excerpt = parsed.line?.let { SourceExcerpt.around(fragSource, it) },
                            rawLog = res.log,
                        ),
                    )
                }
                is ShaderCompileResult.LinkError -> {
                    val parsed = GlslLogParser.parse(res.log)
                    return ShaderValidationOutcome.Invalid(
                        ImportError(
                            code = "E402",
                            stage = Stage.LINK,
                            message = parsed.summary ?: "Shader program link failed.",
                            file = shaderFileName,
                            line = parsed.line,
                            column = parsed.column,
                            excerpt = parsed.line?.let { SourceExcerpt.around(fragSource, it) },
                            rawLog = res.log,
                        ),
                    )
                }
            }

            // 2. Verify single `fragColor` output at location 0 (E504) & active uniform reflection.
            // Note: Android Emulator's host `GLES_V2` Translator (`Android Emulator OpenGL ES
            // Translator`) segfaults QEMU when `glGetFragDataLocation` is called; static fragment
            // output verification in ShaderSourceRules still enforces E504 on that translator while
            // all hardware drivers & non-translator implementations verify via GLES30 directly.
            val reflectionWarnings: List<ImportWarning>
            try {
                if (!shouldSkipFragDataLocationQuery(caps.renderer)) {
                    val fragLoc = GLES30.glGetFragDataLocation(program.programId, "fragColor")
                    if (fragLoc != 0) {
                        return ShaderValidationOutcome.Invalid(
                            ImportError(
                                code = "E504",
                                stage = Stage.REFLECT,
                                message = "$shaderFileName must output to 'fragColor' at location 0 (resolved location $fragLoc).",
                                file = shaderFileName,
                            ),
                        )
                    }
                }

                val reflected = program.activeUniforms().map { u ->
                    ReflectedUniform(name = u.name, glType = u.glType, size = u.size)
                }
                reflectionWarnings = when (
                    val refRes = UniformReflectionValidator.validate(manifest, reflected, fileName = shaderFileName)
                ) {
                    is ReflectionValidationResult.Valid -> refRes.warnings
                    is ReflectionValidationResult.Invalid -> return ShaderValidationOutcome.Invalid(refRes.error)
                }
            } finally {
                program.release()
            }

            // 3. Validate texture dimensions & decoded memory budget BEFORE full decode (E601/E602/E603)
            val effectiveMaxDim = minOf(
                TextureBoundsValidator.MAX_CONTRACT_TEXTURE_DIMENSION,
                caps.maxTextureSize,
            )
            when (val bounds = TextureBoundsValidator.validate(manifest.textures, stagingDir, effectiveMaxDim)) {
                is TextureBoundsResult.Valid -> Unit
                is TextureBoundsResult.Invalid -> return ShaderValidationOutcome.Invalid(bounds.error)
            }

            val loadedTextures = ArrayList<LoadedTexture>(manifest.textures.size)
            for (spec in manifest.textures) {
                val relPath = spec.resolvedPath
                val resolvedFile = TextureBoundsValidator.resolveSafeTextureFile(stagingDir, relPath)
                    ?: return ShaderValidationOutcome.Invalid(
                        ImportError(
                            code = "E603",
                            stage = Stage.TEXTURE,
                            message = "Unsafe texture path '$relPath'.",
                            file = relPath,
                        ),
                    )
                loadedTextures.add(LoadedTexture(spec = spec, absolutePath = resolvedFile.absolutePath))
            }
            val decodedTextures = ArrayList<DecodedTexture>(loadedTextures.size)
            for (loadedTex in loadedTextures) {
                val relPath = loadedTex.spec.resolvedPath
                try {
                    decodedTextures.add(TextureLoader.decode(loadedTex, effectiveMaxDim))
                } catch (t: Throwable) {
                    return ShaderValidationOutcome.Invalid(
                        ImportError(
                            code = "E603",
                            stage = Stage.TEXTURE,
                            message = "Failed to decode texture '$relPath': ${t.message ?: "invalid image"}.",
                            file = relPath,
                            rawLog = t.stackTraceToString(),
                        ),
                    )
                }
            }

            // 4. Trial render through Strike 1's actual HDR + Dual-Kawase Bloom + Composite Renderer
            val resolved = ValueResolver.resolve(manifest)
            val loadedPackage = LoadedPackage(
                id = manifest.id,
                fragSource = fragSource,
                textures = loadedTextures,
                post = manifest.post,
            )

            val renderer = Renderer()
            renderer.init(caps)
            try {
                when (val loadRes = renderer.loadPackage(loadedPackage, preDecodedTextures = decodedTextures)) {
                    is Renderer.LoadResult.Success -> Unit
                    is Renderer.LoadResult.Error -> return ShaderValidationOutcome.Invalid(
                        ImportError(
                            code = "E702",
                            stage = Stage.TRIAL,
                            message = "Trial renderer failed to load package (${loadRes.stage}): ${loadRes.message}",
                            file = shaderFileName,
                            rawLog = loadRes.message,
                        ),
                    )
                }

                // 64x64 warm-up pass
                val warmupSurface = egl.createPbufferSurface(WARMUP_SIZE, WARMUP_SIZE)
                try {
                    if (!egl.makeCurrent(warmupSurface)) {
                        return ShaderValidationOutcome.Invalid(
                            ImportError(
                                code = "E702",
                                stage = Stage.TRIAL,
                                message = "Failed to bind warm-up pbuffer surface.",
                            ),
                        )
                    }
                    renderer.onSurfaceResized(WARMUP_SIZE, WARMUP_SIZE, TierProfile.BALANCED)
                    renderer.renderFrame(
                        timeSec = 0f,
                        inputs = UniformInputs.Neutral,
                        paramValues = resolved.params,
                        postOverride = resolved.post,
                        tier = TierProfile.BALANCED,
                    )
                    GLES30.glFinish()
                } finally {
                    egl.destroySurface(warmupSurface)
                }

                // Fixed 360x640 trial render (short edge 360 <= 512 px)
                val trialSurface = egl.createPbufferSurface(TRIAL_WIDTH, TRIAL_HEIGHT)
                try {
                    if (!egl.makeCurrent(trialSurface)) {
                        return ShaderValidationOutcome.Invalid(
                            ImportError(
                                code = "E702",
                                stage = Stage.TRIAL,
                                message = "Failed to bind trial render pbuffer surface.",
                            ),
                        )
                    }
                    renderer.onSurfaceResized(TRIAL_WIDTH, TRIAL_HEIGHT, TierProfile.BALANCED)

                    val maxSingleMs = trialBudget.effectiveMaxSingleFrameMs(caps.isSoftwareRenderer)
                    val warnMedianMs = trialBudget.effectiveWarnMedianMs(caps.isSoftwareRenderer)
                    val count = trialBudget.frameCount.coerceAtLeast(1)
                    val frameTimesMs = DoubleArray(count)

                    for (frameIdx in 0 until count) {
                        val startNs = clock.monotonicNanos()
                        renderer.renderFrame(
                            timeSec = frameIdx * (1f / 60f),
                            inputs = UniformInputs.Neutral,
                            paramValues = resolved.params,
                            postOverride = resolved.post,
                            tier = TierProfile.BALANCED,
                        )
                        GLES30.glFinish()
                        val elapsedMs = (clock.monotonicNanos() - startNs) / 1_000_000.0
                        frameTimesMs[frameIdx] = elapsedMs

                        if (elapsedMs > maxSingleMs) {
                            return ShaderValidationOutcome.Invalid(
                                ImportError(
                                    code = "E712",
                                    stage = Stage.TRIAL,
                                    message = String.format(
                                        Locale.US,
                                        "Trial frame %d took %.1f ms, exceeding %.1f ms limit.",
                                        frameIdx + 1,
                                        elapsedMs,
                                        maxSingleMs,
                                    ),
                                    file = shaderFileName,
                                ),
                            )
                        }
                    }

                    frameTimesMs.sort()
                    val medianMs = frameTimesMs[frameTimesMs.size / 2]
                    val warnings = ArrayList<ImportWarning>(reflectionWarnings.size + 1).apply {
                        addAll(reflectionWarnings)
                        if (medianMs > warnMedianMs) {
                            add(
                                ImportWarning(
                                    code = "W711",
                                    stage = Stage.TRIAL,
                                    message = String.format(
                                        Locale.US,
                                        "Very heavy on this device (median %.1f ms); expect < 10 FPS.",
                                        medianMs,
                                    ),
                                    file = shaderFileName,
                                ),
                            )
                        }
                    }

                    val previewFile = File(stagingDir, "preview.webp")
                    val generatedPreview = if (!previewFile.exists()) {
                        captureCompositePreviewWebp(previewFile)
                        true
                    } else {
                        false
                    }

                    return ShaderValidationOutcome.Valid(
                        warnings = warnings,
                        medianFrameMs = medianMs,
                        generatedPreview = generatedPreview,
                    )
                } finally {
                    egl.destroySurface(trialSurface)
                }
            } finally {
                renderer.release()
            }
        } finally {
            egl.release()
            EGL14.eglReleaseThread()
        }
    }

    private fun captureCompositePreviewWebp(targetFile: File) {
        val byteCount = TRIAL_WIDTH * TRIAL_HEIGHT * 4
        val readBuf = ByteBuffer.allocateDirect(byteCount).order(ByteOrder.nativeOrder())
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glPixelStorei(GLES30.GL_PACK_ALIGNMENT, 4)
        GLES30.glReadPixels(
            0,
            0,
            TRIAL_WIDTH,
            TRIAL_HEIGHT,
            GLES30.GL_RGBA,
            GLES30.GL_UNSIGNED_BYTE,
            readBuf,
        )

        val raw = ByteArray(byteCount)
        readBuf.rewind()
        readBuf.get(raw)
        val flipped = PixelFlip.flipVerticalRgba(raw, TRIAL_WIDTH, TRIAL_HEIGHT)

        val bitmap = createBitmap(TRIAL_WIDTH, TRIAL_HEIGHT, Bitmap.Config.ARGB_8888)
        try {
            bitmap.copyPixelsFromBuffer(ByteBuffer.wrap(flipped))
            AtomicFile.write(targetFile) { out ->
                check(bitmap.compress(Bitmap.CompressFormat.WEBP_LOSSY, PREVIEW_WEBP_QUALITY, out)) {
                    "Bitmap.compress(WEBP_LOSSY) failed for preview.webp"
                }
            }
        } finally {
            bitmap.recycle()
        }
    }

    companion object {
        const val WARMUP_SIZE: Int = 64
        const val TRIAL_WIDTH: Int = 360
        const val TRIAL_HEIGHT: Int = 640
        private const val PREVIEW_WEBP_QUALITY: Int = 85

        /**
         * Returns true only for Android Emulator's legacy host `GLES_V2` Translator, where
         * calling `GLES30.glGetFragDataLocation` segfaults the host emulator process.
         */
        internal fun shouldSkipFragDataLocationQuery(renderer: String): Boolean =
            renderer.contains("Android Emulator OpenGL ES Translator", ignoreCase = true)
    }
}
