package com.izakfoster.vitro.gl

import android.opengl.GLES30

/**
 * Offscreen render-target format ladder (§3.3):
 * 1. [RGBA16F] (`EXT_color_buffer_float` or `EXT_color_buffer_half_float`)
 * 2. [R11F_G11F_B10F] (`EXT_color_buffer_float`)
 * 3. [RGBA8] LDR fallback (always available)
 */
enum class HdrFormat(
    val internalFormat: Int,
    val format: Int,
    val type: Int,
    val isHdr: Boolean,
    val label: String,
) {
    RGBA16F(
        internalFormat = GLES30.GL_RGBA16F,
        format = GLES30.GL_RGBA,
        type = GLES30.GL_HALF_FLOAT,
        isHdr = true,
        label = "RGBA16F",
    ),
    R11F_G11F_B10F(
        internalFormat = GLES30.GL_R11F_G11F_B10F,
        format = GLES30.GL_RGB,
        type = GLES30.GL_UNSIGNED_INT_10F_11F_11F_REV,
        isHdr = true,
        label = "R11F_G11F_B10F",
    ),
    RGBA8(
        internalFormat = GLES30.GL_RGBA8,
        format = GLES30.GL_RGBA,
        type = GLES30.GL_UNSIGNED_BYTE,
        isHdr = false,
        label = "RGBA8 (LDR)",
    ),
}

data class GpuTimerQuerySupport(
    val extensionAdvertised: Boolean = false,
    val supported: Boolean = false,
    val counterBits: Int = 0,
    val unavailableReason: String? = "Not probed",
)

internal interface GpuTimerProbeBackend {
    fun getTimeElapsedCounterBits(): Pair<Int, Int> // (bits, glError)
    fun queryGpuDisjoint(): Int // glError
    fun genSingleQuery(): Pair<Int, Int> // (queryId, glError)
    fun beginTimeElapsed(queryId: Int): Int // glError
    fun endTimeElapsed(): Int // glError
    fun queryResultAvailable(queryId: Int): Pair<Boolean, Int> // (available, glError)
    fun queryResultUiv(queryId: Int): Int // glError
    fun deleteSingleQuery(queryId: Int)
    fun drainErrors()
}

private object Gles30GpuTimerProbeBackend : GpuTimerProbeBackend {
    override fun getTimeElapsedCounterBits(): Pair<Int, Int> {
        val buf = IntArray(1)
        GLES30.glGetQueryiv(GlCaps.GL_TIME_ELAPSED_EXT, GlCaps.GL_QUERY_COUNTER_BITS_EXT, buf, 0)
        return buf[0] to GLES30.glGetError()
    }

    override fun queryGpuDisjoint(): Int {
        val buf = IntArray(1)
        GLES30.glGetIntegerv(GlCaps.GL_GPU_DISJOINT_EXT, buf, 0)
        return GLES30.glGetError()
    }

    override fun genSingleQuery(): Pair<Int, Int> {
        val ids = IntArray(1)
        GLES30.glGenQueries(1, ids, 0)
        return ids[0] to GLES30.glGetError()
    }

    override fun beginTimeElapsed(queryId: Int): Int {
        GLES30.glBeginQuery(GlCaps.GL_TIME_ELAPSED_EXT, queryId)
        return GLES30.glGetError()
    }

    override fun endTimeElapsed(): Int {
        GLES30.glEndQuery(GlCaps.GL_TIME_ELAPSED_EXT)
        return GLES30.glGetError()
    }

    override fun queryResultAvailable(queryId: Int): Pair<Boolean, Int> {
        val buf = IntArray(1)
        GLES30.glGetQueryObjectuiv(queryId, GLES30.GL_QUERY_RESULT_AVAILABLE, buf, 0)
        return (buf[0] != 0) to GLES30.glGetError()
    }

    override fun queryResultUiv(queryId: Int): Int {
        val buf = IntArray(1)
        GLES30.glGetQueryObjectuiv(queryId, GLES30.GL_QUERY_RESULT, buf, 0)
        return GLES30.glGetError()
    }

    override fun deleteSingleQuery(queryId: Int) {
        if (queryId != 0) {
            GLES30.glDeleteQueries(1, intArrayOf(queryId), 0)
        }
    }

    override fun drainErrors() {
        while (GLES30.glGetError() != GLES30.GL_NO_ERROR) {
            // drain
        }
    }
}

data class GlCaps(
    val glVersion: String,
    val renderer: String,
    val vendor: String,
    val maxTextureSize: Int,
    val extensions: Set<String>,
    val hdrFormat: HdrFormat,
    val isSoftwareRenderer: Boolean,
    val gpuTimerQuery: GpuTimerQuerySupport = GpuTimerQuerySupport(),
) {
    companion object {
        const val EXT_COLOR_BUFFER_FLOAT: String = "GL_EXT_color_buffer_float"
        const val EXT_COLOR_BUFFER_HALF_FLOAT: String = "GL_EXT_color_buffer_half_float"
        const val EXT_DISJOINT_TIMER_QUERY: String = "GL_EXT_disjoint_timer_query"

        // Khronos GL_EXT_disjoint_timer_query token constants (not exposed on android.opengl.GLES30).
        const val GL_QUERY_COUNTER_BITS_EXT: Int = 0x8864
        const val GL_TIME_ELAPSED_EXT: Int = 0x88BF
        const val GL_GPU_DISJOINT_EXT: Int = 0x8FBB

        private val SOFTWARE_RENDERER_MARKERS = listOf(
            "swiftshader",
            "android emulator",
            "llvmpipe",
        )

        fun isSoftwareRendererName(renderer: String): Boolean {
            val lower = renderer.lowercase()
            return SOFTWARE_RENDERER_MARKERS.any { lower.contains(it) }
        }

        /**
         * Returns the ordered HDR format candidates permitted by the context's extensions (§3.3).
         * Each candidate must still be verified via `glCheckFramebufferStatus` on the GL thread.
         */
        fun candidateHdrFormats(extensions: Set<String>): List<HdrFormat> {
            val hasFloat = extensions.contains(EXT_COLOR_BUFFER_FLOAT)
            val hasHalfFloat = extensions.contains(EXT_COLOR_BUFFER_HALF_FLOAT)
            return buildList {
                if (hasFloat || hasHalfFloat) {
                    add(HdrFormat.RGBA16F)
                }
                if (hasFloat) {
                    add(HdrFormat.R11F_G11F_B10F)
                }
                add(HdrFormat.RGBA8)
            }
        }

        /**
         * Probes `GL_EXT_disjoint_timer_query` capability on the current GLES 3.0 context using
         * a complete, non-blocking query lifecycle with strict error draining and cleanup so
         * probing never leaves GL state corrupted.
         */
        internal fun probeGpuTimerQuery(
            extensions: Set<String>,
            backend: GpuTimerProbeBackend = Gles30GpuTimerProbeBackend,
        ): GpuTimerQuerySupport {
            if (!extensions.contains(EXT_DISJOINT_TIMER_QUERY)) {
                return GpuTimerQuerySupport(
                    extensionAdvertised = false,
                    supported = false,
                    counterBits = 0,
                    unavailableReason = "Extension $EXT_DISJOINT_TIMER_QUERY not advertised",
                )
            }

            fun fail(reason: String, bits: Int = 0): GpuTimerQuerySupport = GpuTimerQuerySupport(
                extensionAdvertised = true,
                supported = false,
                counterBits = bits,
                unavailableReason = reason,
            )

            var queryId = 0
            var queryActive = false
            try {
                backend.drainErrors()

                val (counterBits, bitsErr) = backend.getTimeElapsedCounterBits()
                if (bitsErr != GLES30.GL_NO_ERROR) {
                    return fail("glGetQueryiv(GL_QUERY_COUNTER_BITS_EXT) error 0x${bitsErr.toString(16)}")
                }
                if (counterBits <= 0) {
                    return fail("GL_QUERY_COUNTER_BITS_EXT returned $counterBits (timer unsupported)", bits = counterBits)
                }

                val disjointErr = backend.queryGpuDisjoint()
                if (disjointErr != GLES30.GL_NO_ERROR) {
                    return fail("glGetIntegerv(GL_GPU_DISJOINT_EXT) error 0x${disjointErr.toString(16)}", bits = counterBits)
                }

                val (genId, genErr) = backend.genSingleQuery()
                if (genErr != GLES30.GL_NO_ERROR || genId == 0) {
                    return fail("glGenQueries failed (err=0x${genErr.toString(16)}, id=$genId)", bits = counterBits)
                }
                queryId = genId

                val beginErr = backend.beginTimeElapsed(queryId)
                if (beginErr != GLES30.GL_NO_ERROR) {
                    return fail("glBeginQuery(GL_TIME_ELAPSED_EXT) error 0x${beginErr.toString(16)}", bits = counterBits)
                }
                queryActive = true

                val endErr = backend.endTimeElapsed()
                queryActive = false
                if (endErr != GLES30.GL_NO_ERROR) {
                    return fail("glEndQuery(GL_TIME_ELAPSED_EXT) error 0x${endErr.toString(16)}", bits = counterBits)
                }

                val (available, availErr) = backend.queryResultAvailable(queryId)
                if (availErr != GLES30.GL_NO_ERROR) {
                    return fail("glGetQueryObjectuiv(GL_QUERY_RESULT_AVAILABLE) error 0x${availErr.toString(16)}", bits = counterBits)
                }

                if (available) {
                    val resultErr = backend.queryResultUiv(queryId)
                    if (resultErr != GLES30.GL_NO_ERROR) {
                        return fail("glGetQueryObjectuiv(GL_QUERY_RESULT) error 0x${resultErr.toString(16)}", bits = counterBits)
                    }
                }

                return GpuTimerQuerySupport(
                    extensionAdvertised = true,
                    supported = true,
                    counterBits = counterBits,
                    unavailableReason = null,
                )
            } catch (t: Throwable) {
                return fail("GPU timer probe threw ${t::class.java.simpleName}: ${t.message ?: "error"}")
            } finally {
                if (queryActive) {
                    try {
                        backend.endTimeElapsed()
                    } catch (_: Throwable) {
                        // Best-effort probe cleanup.
                    }
                }
                if (queryId != 0) {
                    try {
                        backend.deleteSingleQuery(queryId)
                    } catch (_: Throwable) {
                        // Best-effort probe cleanup.
                    }
                }
                try {
                    backend.drainErrors()
                } catch (_: Throwable) {
                    // Best-effort probe cleanup.
                }
            }
        }

        /**
         * Queries the currently bound OpenGL ES 3.0 context and probes the HDR format ladder
         * via real FBO completeness checks (`glCheckFramebufferStatus`) and optional GPU timer queries.
         */
        fun queryCurrentContext(forceLdr: Boolean = false): GlCaps {
            val version = GLES30.glGetString(GLES30.GL_VERSION).orEmpty()
            val renderer = GLES30.glGetString(GLES30.GL_RENDERER).orEmpty()
            val vendor = GLES30.glGetString(GLES30.GL_VENDOR).orEmpty()

            val maxTexBuf = IntArray(1)
            GLES30.glGetIntegerv(GLES30.GL_MAX_TEXTURE_SIZE, maxTexBuf, 0)
            val maxTextureSize = maxTexBuf[0].coerceAtLeast(1024)

            val extensions = queryExtensions()
            val hdrFormat = if (forceLdr) {
                HdrFormat.RGBA8
            } else {
                probeHdrFormat(candidateHdrFormats(extensions))
            }
            val gpuTimerQuery = probeGpuTimerQuery(extensions)

            return GlCaps(
                glVersion = version,
                renderer = renderer,
                vendor = vendor,
                maxTextureSize = maxTextureSize,
                extensions = extensions,
                hdrFormat = hdrFormat,
                isSoftwareRenderer = isSoftwareRendererName(renderer),
                gpuTimerQuery = gpuTimerQuery,
            )
        }

        internal fun probeFboCompleteness(format: HdrFormat): Boolean {
            val texIds = IntArray(1)
            val fboIds = IntArray(1)
            GLES30.glGenTextures(1, texIds, 0)
            GLES30.glGenFramebuffers(1, fboIds, 0)
            try {
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texIds[0])
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
                GLES30.glTexImage2D(
                    GLES30.GL_TEXTURE_2D,
                    0,
                    format.internalFormat,
                    4,
                    4,
                    0,
                    format.format,
                    format.type,
                    null,
                )
                val texErr = GLES30.glGetError()
                if (texErr != GLES30.GL_NO_ERROR) {
                    return false
                }

                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboIds[0])
                GLES30.glFramebufferTexture2D(
                    GLES30.GL_FRAMEBUFFER,
                    GLES30.GL_COLOR_ATTACHMENT0,
                    GLES30.GL_TEXTURE_2D,
                    texIds[0],
                    0,
                )
                val status = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER)
                return status == GLES30.GL_FRAMEBUFFER_COMPLETE
            } finally {
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
                GLES30.glDeleteFramebuffers(1, fboIds, 0)
                GLES30.glDeleteTextures(1, texIds, 0)
                // Drain any error generated by probing an unsupported candidate format.
                while (GLES30.glGetError() != GLES30.GL_NO_ERROR) {
                    // drain
                }
            }
        }

        private fun probeHdrFormat(candidates: List<HdrFormat>): HdrFormat {
            for (candidate in candidates) {
                if (candidate == HdrFormat.RGBA8) return HdrFormat.RGBA8
                if (probeFboCompleteness(candidate)) {
                    return candidate
                }
            }
            return HdrFormat.RGBA8
        }

        private fun queryExtensions(): Set<String> {
            val countBuf = IntArray(1)
            GLES30.glGetIntegerv(GLES30.GL_NUM_EXTENSIONS, countBuf, 0)
            val count = countBuf[0]
            if (count > 0) {
                val set = HashSet<String>(count)
                for (i in 0 until count) {
                    val ext = GLES30.glGetStringi(GLES30.GL_EXTENSIONS, i)
                    if (!ext.isNullOrEmpty()) {
                        set.add(ext)
                    }
                }
                return set
            }
            val raw = GLES30.glGetString(GLES30.GL_EXTENSIONS).orEmpty()
            return raw.split(' ').filter { it.isNotEmpty() }.toSet()
        }
    }
}

fun interface GlCapsProvider {
    fun probe(): GlCaps
}

object DefaultGlCapsProvider : GlCapsProvider {
    override fun probe(): GlCaps = GlCaps.queryCurrentContext()
}
