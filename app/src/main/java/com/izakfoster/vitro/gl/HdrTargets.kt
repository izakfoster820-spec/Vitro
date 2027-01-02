package com.izakfoster.vitro.gl

import android.opengl.GLES30

data class RenderTarget(
    val fboId: Int,
    val textureId: Int,
    val width: Int,
    val height: Int,
)

/**
 * Owns the HDR scene target and Dual-Kawase bloom mip chain FBOs (§3.3, §3.4, B8–B10).
 *
 * All offscreen attachments use `GL_LINEAR` + `GL_CLAMP_TO_EDGE` with no depth/stencil/MSAA.
 * FBO invalidation strictly passes [GLES30.GL_COLOR_ATTACHMENT0] (never `GL_COLOR`).
 */
class HdrTargets(
    private val preferredFormat: HdrFormat,
) {
    private val colorAttachment0 = intArrayOf(GLES30.GL_COLOR_ATTACHMENT0)

    var activeFormat: HdrFormat = preferredFormat
        private set

    var sceneTarget: RenderTarget? = null
        private set

    var bloomDownTargets: List<RenderTarget> = emptyList()
        private set

    var bloomUpTargets: List<RenderTarget> = emptyList()
        private set

    private var allocatedSurfaceW: Int = 0
    private var allocatedSurfaceH: Int = 0
    private var allocatedCeilings: RenderCeilings? = null

    val isAllocated: Boolean
        get() = sceneTarget != null

    /**
     * Ensures scene and bloom FBOs exist for the requested surface size and tier.
     * Reallocates cleanly on resize or tier switch without leaking textures or FBOs.
     */
    fun ensureAllocated(surfaceWidth: Int, surfaceHeight: Int, tier: TierProfile): Boolean =
        ensureAllocated(surfaceWidth, surfaceHeight, RenderCeilings.fromTier(tier))

    /**
     * Ensures scene and bloom FBOs exist for the requested surface size and [ceilings].
     * Reallocates cleanly on resize or ceiling change without leaking textures or FBOs.
     */
    fun ensureAllocated(surfaceWidth: Int, surfaceHeight: Int, ceilings: RenderCeilings): Boolean {
        if (surfaceWidth <= 0 || surfaceHeight <= 0) return false
        if (isAllocated &&
            allocatedSurfaceW == surfaceWidth &&
            allocatedSurfaceH == surfaceHeight &&
            allocatedCeilings == ceilings
        ) {
            return true
        }

        release()

        val sceneSize = ceilings.sceneSize(surfaceWidth, surfaceHeight)
        val mipSizes = ceilings.bloomMipSizes(sceneSize.width, sceneSize.height)

        for (candidate in fallbackLadder(preferredFormat)) {
            if (tryAllocateAll(candidate, sceneSize, mipSizes)) {
                activeFormat = candidate
                allocatedSurfaceW = surfaceWidth
                allocatedSurfaceH = surfaceHeight
                allocatedCeilings = ceilings
                return true
            }
            release()
        }
        return false
    }

    /**
     * Invalidates an offscreen FBO's color attachment so tile-based GPUs skip unnecessary
     * write-back to main memory (B9). Strictly passes [GLES30.GL_COLOR_ATTACHMENT0].
     */
    fun invalidate(target: RenderTarget) {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, target.fboId)
        GLES30.glInvalidateFramebuffer(GLES30.GL_FRAMEBUFFER, 1, colorAttachment0, 0)
    }

    fun release() {
        val fbos = ArrayList<Int>(1 + bloomDownTargets.size + bloomUpTargets.size)
        val textures = ArrayList<Int>(1 + bloomDownTargets.size + bloomUpTargets.size)

        sceneTarget?.let {
            fbos.add(it.fboId)
            textures.add(it.textureId)
        }
        for (t in bloomDownTargets) {
            fbos.add(t.fboId)
            textures.add(t.textureId)
        }
        for (t in bloomUpTargets) {
            fbos.add(t.fboId)
            textures.add(t.textureId)
        }

        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)

        if (fbos.isNotEmpty()) {
            GLES30.glDeleteFramebuffers(fbos.size, fbos.toIntArray(), 0)
        }
        if (textures.isNotEmpty()) {
            GLES30.glDeleteTextures(textures.size, textures.toIntArray(), 0)
        }

        sceneTarget = null
        bloomDownTargets = emptyList()
        bloomUpTargets = emptyList()
        allocatedSurfaceW = 0
        allocatedSurfaceH = 0
        allocatedCeilings = null
    }

    private fun tryAllocateAll(
        format: HdrFormat,
        sceneSize: SizePx,
        mipSizes: List<SizePx>,
    ): Boolean {
        val scene = createTarget(sceneSize.width, sceneSize.height, format) ?: return false
        sceneTarget = scene

        val down = ArrayList<RenderTarget>(mipSizes.size)
        for (size in mipSizes) {
            val target = createTarget(size.width, size.height, format) ?: run {
                bloomDownTargets = down
                return false
            }
            down.add(target)
        }
        bloomDownTargets = down

        val upCount = (mipSizes.size - 1).coerceAtLeast(0)
        val up = ArrayList<RenderTarget>(upCount)
        for (i in 0 until upCount) {
            val size = mipSizes[i]
            val target = createTarget(size.width, size.height, format) ?: run {
                bloomUpTargets = up
                return false
            }
            up.add(target)
        }
        bloomUpTargets = up

        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
        return true
    }

    private fun createTarget(width: Int, height: Int, format: HdrFormat): RenderTarget? {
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
            format.internalFormat,
            width,
            height,
            0,
            format.format,
            format.type,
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
                // drain probe error before falling back
            }
            return null
        }

        return RenderTarget(fboId = fboId, textureId = texId, width = width, height = height)
    }

    private fun fallbackLadder(preferred: HdrFormat): List<HdrFormat> = when (preferred) {
        HdrFormat.RGBA16F -> listOf(HdrFormat.RGBA16F, HdrFormat.R11F_G11F_B10F, HdrFormat.RGBA8)
        HdrFormat.R11F_G11F_B10F -> listOf(HdrFormat.R11F_G11F_B10F, HdrFormat.RGBA8)
        HdrFormat.RGBA8 -> listOf(HdrFormat.RGBA8)
    }
}
