package com.izakfoster.vitro.gl

import android.graphics.PixelFormat
import android.media.ImageReader
import android.opengl.GLES30
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.izakfoster.vitro.pkg.model.BloomSpec
import com.izakfoster.vitro.pkg.model.LoadedPackage
import com.izakfoster.vitro.pkg.model.LoadedTexture
import com.izakfoster.vitro.pkg.model.ParamValue
import com.izakfoster.vitro.pkg.model.PostSpec
import com.izakfoster.vitro.pkg.model.TextureColorSpace
import com.izakfoster.vitro.pkg.model.TextureFilter
import com.izakfoster.vitro.pkg.model.TextureSpec
import com.izakfoster.vitro.pkg.model.TextureWrap
import com.izakfoster.vitro.pkg.model.TonemapMode
import com.izakfoster.vitro.signals.UniformInputs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.CRC32
import java.util.zip.Deflater
import kotlin.math.abs

@RunWith(AndroidJUnit4::class)
class RenderPipelineInstrumentedTest {

    // Gate 1: constant 0.18 shader with bloom off -> srgb(aces(0.18 * exposure)) +/- 2/255
    @Test
    fun constantRadianceMatchesAcesSrgbCompositeWithinTolerance() {
        withPbuffer(width = 64, height = 64) { _, _ ->
            val caps = GlCaps.queryCurrentContext()
            val renderer = Renderer()
            renderer.init(caps)
            try {
                val pkg = LoadedPackage(
                    id = "const-018",
                    fragSource = CONSTANT_018_FRAG,
                    post = PostSpec(
                        exposure = 1.0f,
                        tonemap = TonemapMode.ACES,
                        bloom = BloomSpec(enabled = false),
                    ),
                )
                assertTrue(renderer.loadPackage(pkg) is Renderer.LoadResult.Success)
                renderer.onSurfaceResized(64, 64, TierProfile.ULTRA)

                // Exposure = 1.0 -> hand-derived srgb(aces_hill(0.18)) * 255 = 91.37 -> 91 +/- 2
                renderer.renderFrame(
                    timeSec = 0f,
                    inputs = UniformInputs.Neutral,
                    paramValues = emptyMap(),
                    postOverride = null,
                    tier = TierProfile.ULTRA,
                )
                val px1 = readCenterRgb(64, 64)
                assertRgbNear(expectedR = 91, expectedG = 91, expectedB = 91, actual = px1, tol = 2)

                // Exposure = 2.0 -> hand-derived srgb(aces_hill(0.36)) * 255 = 140.67 -> 141 +/- 2
                renderer.renderFrame(
                    timeSec = 0f,
                    inputs = UniformInputs.Neutral,
                    paramValues = emptyMap(),
                    postOverride = pkg.post.copy(exposure = 2.0f),
                    tier = TierProfile.ULTRA,
                )
                val px2 = readCenterRgb(64, 64)
                assertRgbNear(expectedR = 141, expectedG = 141, expectedB = 141, actual = px2, tol = 2)

                assertEquals(0, renderer.glErrorCount)
            } finally {
                renderer.release()
            }
        }
    }

    // Gate 2: NaN-emitting shader with bloom on -> no pixel > 8 px from NaN region is black
    @Test
    fun nanEmittingShaderWithBloomSanitizesAndNeverPoisonsSurroundingPixels() {
        val width = 128
        val height = 128
        withPbuffer(width = width, height = height) { _, _ ->
            val caps = GlCaps.queryCurrentContext()
            val renderer = Renderer()
            renderer.init(caps)
            try {
                val pkg = LoadedPackage(
                    id = "nan-region",
                    fragSource = NAN_CENTER_FRAG,
                    post = PostSpec(
                        exposure = 1.0f,
                        tonemap = TonemapMode.ACES,
                        bloom = BloomSpec(
                            enabled = true,
                            threshold = 0.2f,
                            knee = 0.5f,
                            intensity = 0.8f,
                            radius = 0.85f,
                        ),
                    ),
                )
                assertTrue(renderer.loadPackage(pkg) is Renderer.LoadResult.Success)

                for (tier in listOf(TierProfile.BALANCED, TierProfile.ULTRA)) {
                    renderer.onSurfaceResized(width, height, tier)
                    renderer.renderFrame(
                        timeSec = 0f,
                        inputs = UniformInputs.Neutral,
                        paramValues = mapOf("pZero" to ParamValue.FloatValue(0f)),
                        postOverride = null,
                        tier = tier,
                    )

                    val pixels = readAllRgba(width, height)
                    // NaN box in shader is vUv [0.48, 0.52)^2 -> surface pixels [61, 67) x [61, 67).
                    // Every pixel > 8 px outside this region must remain bright (not poisoned black).
                    var checkedCount = 0
                    for (y in 0 until height) {
                        for (x in 0 until width) {
                            val distX = when {
                                x < 61 -> 61 - x
                                x >= 67 -> x - 66
                                else -> 0
                            }
                            val distY = when {
                                y < 61 -> 61 - y
                                y >= 67 -> y - 66
                                else -> 0
                            }
                            if (maxOf(distX, distY) > 8) {
                                checkedCount++
                                val idx = (y * width + x) * 4
                                val r = pixels[idx].toInt() and 0xFF
                                val g = pixels[idx + 1].toInt() and 0xFF
                                val b = pixels[idx + 2].toInt() and 0xFF
                                assertTrue(
                                    "Tier $tier poisoned pixel ($x,$y) to ($r,$g,$b)",
                                    r > 80 && g > 80 && b > 80,
                                )
                            }
                        }
                    }
                    assertTrue(checkedCount > 10_000)
                }
                assertEquals(0, renderer.glErrorCount)
            } finally {
                renderer.release()
            }
        }
    }

    // Gate 3: HdrTargets picks RGBA16F on the emulator and forced-LDR path still renders
    @Test
    fun hdrTargetsSelectsRgba16fOnEmulatorAndForcedLdrPathRenders() {
        withPbuffer(width = 127, height = 129) { _, _ ->
            val defaultCaps = GlCaps.queryCurrentContext(forceLdr = false)
            assertEquals(
                "Emulator must support RGBA16F (extensions=${defaultCaps.extensions})",
                HdrFormat.RGBA16F,
                defaultCaps.hdrFormat,
            )

            val targets = HdrTargets(defaultCaps.hdrFormat)
            try {
                for (tier in TierProfile.entries) {
                    assertTrue(targets.ensureAllocated(127, 129, tier))
                    assertEquals(HdrFormat.RGBA16F, targets.activeFormat)
                    assertEquals(tier.bloomDownPasses, targets.bloomDownTargets.size)
                    assertEquals(tier.bloomUpPasses, targets.bloomUpTargets.size)
                }
            } finally {
                targets.release()
            }

            // Forced-LDR path
            val ldrCaps = GlCaps.queryCurrentContext(forceLdr = true)
            assertEquals(HdrFormat.RGBA8, ldrCaps.hdrFormat)
            val renderer = Renderer()
            renderer.init(ldrCaps)
            try {
                val pkg = LoadedPackage(
                    id = "ldr-check",
                    fragSource = WARM_COLOR_FRAG,
                    post = PostSpec(
                        exposure = 1.0f,
                        tonemap = TonemapMode.ACES,
                        bloom = BloomSpec(enabled = true, threshold = 0.5f, intensity = 0.6f),
                    ),
                )
                assertTrue(renderer.loadPackage(pkg) is Renderer.LoadResult.Success)
                renderer.onSurfaceResized(127, 129, TierProfile.BALANCED)
                renderer.renderFrame(
                    timeSec = 0f,
                    inputs = UniformInputs.Neutral,
                    paramValues = emptyMap(),
                    postOverride = null,
                    tier = TierProfile.BALANCED,
                )
                assertEquals(HdrFormat.RGBA8, renderer.activeHdrFormat)
                val (r, g, b) = readCenterRgb(127, 129)
                assertTrue("Expected warm non-black LDR output, got ($r,$g,$b)", r > g && g > b && b > 20)
                assertEquals(0, renderer.glErrorCount)
            } finally {
                renderer.release()
            }
        }
    }

    // Gate 4: TextureLoader preserves unpremultiplied RGB when A=0 (linear) and linearizes sRGB in hardware
    @Test
    fun textureLoaderPreservesUnpremultipliedLinearRgbAndLinearizesSrgbInHardware() {
        val cacheDir = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val linearFile = File(cacheDir, "test_linear_a0.png")
        val srgbFile = File(cacheDir, "test_srgb_mid.png")
        writeSolidRgbaPng(linearFile, width = 16, height = 16, r = 200, g = 120, b = 40, a = 0)
        writeSolidRgbaPng(srgbFile, width = 16, height = 16, r = 128, g = 128, b = 128, a = 255)

        try {
            withPbuffer(width = 32, height = 32) { _, _ ->
                val caps = GlCaps.queryCurrentContext()
                val passthrough = (ShaderProgram.compile(TEXTURE_PASSTHROUGH_FRAG) as ShaderCompileResult.Success).program
                val linearSpec = TextureSpec(
                    uniform = "tTex",
                    file = "textures/data.png",
                    colorSpace = TextureColorSpace.LINEAR,
                    filter = TextureFilter.NEAREST,
                    wrap = TextureWrap.CLAMP,
                    mipmaps = false,
                )
                val srgbSpec = TextureSpec(
                    uniform = "tTex",
                    file = "textures/color.png",
                    colorSpace = TextureColorSpace.SRGB,
                    filter = TextureFilter.LINEAR,
                    wrap = TextureWrap.CLAMP,
                    mipmaps = true,
                )

                val linearTex = TextureLoader.loadAndUpload(
                    LoadedTexture(linearSpec, linearFile.absolutePath),
                    caps.maxTextureSize,
                )
                val srgbTex = TextureLoader.loadAndUpload(
                    LoadedTexture(srgbSpec, srgbFile.absolutePath),
                    caps.maxTextureSize,
                )

                try {
                    val texLoc = passthrough.uniformLocation("tTex")
                    assertTrue(texLoc >= 0)

                    // 1) Linear texture with A=0 must retain exact RGB (200, 120, 40)
                    GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
                    GLES30.glViewport(0, 0, 32, 32)
                    passthrough.use()
                    GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
                    GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, linearTex.textureId)
                    passthrough.setInt(texLoc, 0)
                    GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)

                    val linearRgb = readCenterRgb(32, 32)
                    assertRgbNear(200, 120, 40, linearRgb, tol = 1)

                    // 2) sRGB texture (128/255) linearized by GL_SRGB8_ALPHA8 -> 0.21586 * 255 = 55 +/- 2
                    GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, srgbTex.textureId)
                    GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)

                    val srgbRgb = readCenterRgb(32, 32)
                    assertRgbNear(55, 55, 55, srgbRgb, tol = 2)

                    assertEquals(GLES30.GL_NO_ERROR, GLES30.glGetError())
                } finally {
                    TextureLoader.deleteAll(listOf(linearTex, srgbTex))
                    passthrough.release()
                }
            }
        } finally {
            linearFile.delete()
            srgbFile.delete()
        }
    }

    // Gate 5: detachSurfaceBlocking + re-attach preserves EGLContext & program; release + rebuild renders same pixel
    @Test
    fun detachPreservesContextAndProgramWhileReleaseAndRebuildRendersIdenticalPixel() {
        val pkg = LoadedPackage(
            id = "const-018-rt",
            fragSource = CONSTANT_018_FRAG,
            post = PostSpec(
                exposure = 1.0f,
                tonemap = TonemapMode.ACES,
                bloom = BloomSpec(enabled = false),
            ),
        )
        val config = RenderConfig(loadedPackage = pkg, effectiveTier = TierProfile.ULTRA)

        val reader1 = ImageReader.newInstance(64, 64, PixelFormat.RGBA_8888, 2)
        val reader2 = ImageReader.newInstance(64, 64, PixelFormat.RGBA_8888, 2)
        val reader3 = ImageReader.newInstance(64, 64, PixelFormat.RGBA_8888, 2)
        val rt1 = RenderThread("TestRT-1", DefaultGlCapsProvider)
        var rt2: RenderThread? = null

        try {
            rt1.applyConfig(config)
            rt1.attachSurface(reader1.surface, 64, 64)
            assertTrue("First drawFrameBlocking must succeed", rt1.drawFrameBlocking(10_000L))
            val pxBeforeDetach = readImageReaderCenterRgb(reader1)
            assertRgbNear(91, 91, 91, pxBeforeDetach, tol = 2)

            val statsBefore = rt1.stats.value
            assertEquals(1, statsBefore.contextGeneration)
            assertEquals(1, statsBefore.programCompileCount)
            assertEquals(0, statsBefore.glErrorCount)

            // Detach window surface (binds 1x1 pbuffer) and attach a brand-new surface
            rt1.detachSurfaceBlocking(1000L)
            rt1.attachSurface(reader2.surface, 64, 64)
            assertTrue("Post-reattach drawFrameBlocking must succeed", rt1.drawFrameBlocking(10_000L))
            val pxAfterReattach = readImageReaderCenterRgb(reader2)

            val statsAfter = rt1.stats.value
            assertEquals("EGLContext must survive detach/reattach", 1, statsAfter.contextGeneration)
            assertEquals("ShaderProgram must not recompile on detach/reattach", 1, statsAfter.programCompileCount)
            assertEquals("Reattached surface must render identical pixel", pxBeforeDetach, pxAfterReattach)
            assertEquals(0, statsAfter.glErrorCount)

            // Simulate full context loss: release entire RenderThread/EGLContext and rebuild from LoadedPackage
            rt1.release()

            rt2 = RenderThread("TestRT-2", DefaultGlCapsProvider).apply {
                applyConfig(config)
                attachSurface(reader3.surface, 64, 64)
            }
            assertTrue("Rebuilt drawFrameBlocking must succeed", rt2.drawFrameBlocking(10_000L))
            val pxAfterRebuild = readImageReaderCenterRgb(reader3)
            assertEquals("Rebuilt context must render identical pixel", pxBeforeDetach, pxAfterRebuild)
            assertEquals(0, rt2.stats.value.glErrorCount)
        } finally {
            rt1.release()
            rt2?.release()
            reader1.close()
            reader2.close()
            reader3.close()
        }
    }

    // Gate 6: detachSurfaceBlocking returns within 1 s while frames are actively being submitted
    @Test
    fun detachSurfaceBlockingReturnsWithinOneSecondDuringActiveRendering() {
        val drainThread = HandlerThread("ImageReaderDrain").apply { start() }
        val drainHandler = Handler(drainThread.looper)
        val reader = ImageReader.newInstance(128, 128, PixelFormat.RGBA_8888, 4)
        reader.setOnImageAvailableListener(
            { r -> r.acquireLatestImage()?.close() },
            drainHandler,
        )

        val renderThread = RenderThread("TestRT-Detach", DefaultGlCapsProvider)
        try {
            val pkg = LoadedPackage(
                id = "animated-detach",
                fragSource = ANIMATED_HDR_FRAG,
                post = PostSpec(
                    exposure = 1.0f,
                    tonemap = TonemapMode.ACES,
                    bloom = BloomSpec(enabled = true, threshold = 0.8f, intensity = 0.6f),
                ),
            )
            renderThread.applyConfig(RenderConfig(loadedPackage = pkg, effectiveTier = TierProfile.BALANCED))
            renderThread.attachSurface(reader.surface, 128, 128)
            renderThread.setGate(true)

            // Wait until Choreographer has actively submitted at least 5 frames
            val deadline = SystemClock.uptimeMillis() + 5_000L
            while (renderThread.stats.value.framesRendered < 5L && SystemClock.uptimeMillis() < deadline) {
                Thread.sleep(20)
            }
            assertTrue(
                "Expected active frames before detach, got ${renderThread.stats.value.framesRendered}",
                renderThread.stats.value.framesRendered >= 5L,
            )

            val startMs = SystemClock.uptimeMillis()
            renderThread.detachSurfaceBlocking(1000L)
            val detachDurationMs = SystemClock.uptimeMillis() - startMs

            assertTrue(
                "detachSurfaceBlocking took ${detachDurationMs} ms (must be < 1000 ms)",
                detachDurationMs < 1000L,
            )
            assertEquals(0, renderThread.stats.value.glErrorCount)
        } finally {
            renderThread.release()
            reader.close()
            drainThread.quitSafely()
        }
    }

    // Reflection + 50x tier switch GL-error sweep on odd dimensions
    @Test
    fun shaderReflectionAndFiftyTierSwitchesProduceZeroGlErrors() {
        withPbuffer(width = 127, height = 129) { _, _ ->
            val compiled = ShaderProgram.compile(REFLECTION_FRAG) as ShaderCompileResult.Success
            try {
                val byName = compiled.program.activeUniforms().associateBy { it.name }
                assertEquals(GLES30.GL_FLOAT, byName["uTime"]?.glType)
                assertEquals(GLES30.GL_FLOAT_VEC3, byName["pTint"]?.glType)
                assertEquals(GLES30.GL_BOOL, byName["pFlag"]?.glType)
                assertEquals(GLES30.GL_INT, byName["pMode"]?.glType)
                assertEquals(GLES30.GL_SAMPLER_2D, byName["tNoise"]?.glType)
                assertTrue(byName.values.all { it.location >= 0 })
            } finally {
                compiled.program.release()
            }

            val caps = GlCaps.queryCurrentContext()
            val renderer = Renderer()
            renderer.init(caps)
            try {
                val pkg = LoadedPackage(
                    id = "tier-sweep",
                    fragSource = ANIMATED_HDR_FRAG,
                    post = PostSpec(bloom = BloomSpec(enabled = true, threshold = 0.8f, intensity = 0.6f)),
                )
                assertTrue(renderer.loadPackage(pkg) is Renderer.LoadResult.Success)
                val tiers = TierProfile.entries
                for (i in 0 until 50) {
                    val tier = tiers[i % tiers.size]
                    renderer.onSurfaceResized(127, 129, tier)
                    renderer.renderFrame(
                        timeSec = i * 0.016f,
                        inputs = UniformInputs.Neutral,
                        paramValues = emptyMap(),
                        postOverride = null,
                        tier = tier,
                    )
                }
                assertEquals(0, renderer.glErrorCount)
            } finally {
                renderer.release()
            }
        }
    }

    private fun withPbuffer(width: Int, height: Int, block: (EglCore, android.opengl.EGLSurface) -> Unit) {
        val egl = EglCore()
        assertTrue("EglCore.init() failed", egl.init())
        val pbuffer = egl.createPbufferSurface(width, height)
        try {
            assertTrue("EglCore.makeCurrent(pbuffer) failed", egl.makeCurrent(pbuffer))
            block(egl, pbuffer)
        } finally {
            egl.destroySurface(pbuffer)
            egl.release()
        }
    }

    private fun readCenterRgb(width: Int, height: Int): Triple<Int, Int, Int> {
        val buf = ByteBuffer.allocateDirect(4).order(ByteOrder.nativeOrder())
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glFinish()
        GLES30.glReadPixels(width / 2, height / 2, 1, 1, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, buf)
        return Triple(
            buf.get(0).toInt() and 0xFF,
            buf.get(1).toInt() and 0xFF,
            buf.get(2).toInt() and 0xFF,
        )
    }

    private fun readAllRgba(width: Int, height: Int): ByteArray {
        val buf = ByteBuffer.allocateDirect(width * height * 4).order(ByteOrder.nativeOrder())
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glFinish()
        GLES30.glReadPixels(0, 0, width, height, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, buf)
        val out = ByteArray(width * height * 4)
        buf.rewind()
        buf.get(out)
        return out
    }

    private fun readImageReaderCenterRgb(reader: ImageReader): Triple<Int, Int, Int> {
        val result = AtomicReference<Triple<Int, Int, Int>?>()
        val latch = CountDownLatch(1)
        val deadline = SystemClock.uptimeMillis() + 3_000L
        while (SystemClock.uptimeMillis() < deadline) {
            val img = reader.acquireLatestImage()
            if (img != null) {
                try {
                    val plane = img.planes[0]
                    val x = img.width / 2
                    val y = img.height / 2
                    val offset = y * plane.rowStride + x * plane.pixelStride
                    val buf = plane.buffer
                    result.set(
                        Triple(
                            buf.get(offset).toInt() and 0xFF,
                            buf.get(offset + 1).toInt() and 0xFF,
                            buf.get(offset + 2).toInt() and 0xFF,
                        ),
                    )
                    latch.countDown()
                    break
                } finally {
                    img.close()
                }
            }
            Thread.sleep(10)
        }
        assertTrue("Timed out waiting for ImageReader frame", latch.await(100, TimeUnit.MILLISECONDS))
        return checkNotNull(result.get())
    }

    private fun assertRgbNear(
        expectedR: Int,
        expectedG: Int,
        expectedB: Int,
        actual: Triple<Int, Int, Int>,
        tol: Int,
    ) {
        val (r, g, b) = actual
        assertTrue("R expected $expectedR +/- $tol, got $r", abs(r - expectedR) <= tol)
        assertTrue("G expected $expectedG +/- $tol, got $g", abs(g - expectedG) <= tol)
        assertTrue("B expected $expectedB +/- $tol, got $b", abs(b - expectedB) <= tol)
    }

    /**
     * Writes a minimal valid 8-bit RGBA PNG directly to disk so Android/Skia Bitmap
     * encoders never premultiply or strip RGB channels when alpha == 0.
     */
    private fun writeSolidRgbaPng(file: File, width: Int, height: Int, r: Int, g: Int, b: Int, a: Int) {
        val raw = ByteArray(height * (1 + width * 4))
        var pos = 0
        for (y in 0 until height) {
            raw[pos++] = 0 // filter type None
            for (x in 0 until width) {
                raw[pos++] = r.toByte()
                raw[pos++] = g.toByte()
                raw[pos++] = b.toByte()
                raw[pos++] = a.toByte()
            }
        }
        val compressed = deflate(raw)

        val baos = ByteArrayOutputStream()
        val out = DataOutputStream(baos)
        // PNG signature
        out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))

        val ihdr = ByteArrayOutputStream().apply {
            DataOutputStream(this).apply {
                writeInt(width)
                writeInt(height)
                writeByte(8) // bit depth
                writeByte(6) // color type RGBA
                writeByte(0) // compression
                writeByte(0) // filter
                writeByte(0) // interlace
            }
        }.toByteArray()
        writePngChunk(out, "IHDR", ihdr)
        writePngChunk(out, "IDAT", compressed)
        writePngChunk(out, "IEND", ByteArray(0))
        out.flush()

        file.writeBytes(baos.toByteArray())
        assertNotNull(file.takeIf { it.exists() && it.length() > 0 })
    }

    private fun deflate(input: ByteArray): ByteArray {
        val deflater = Deflater()
        deflater.setInput(input)
        deflater.finish()
        val out = ByteArrayOutputStream()
        val buf = ByteArray(1024)
        while (!deflater.finished()) {
            val n = deflater.deflate(buf)
            out.write(buf, 0, n)
        }
        deflater.end()
        return out.toByteArray()
    }

    private fun writePngChunk(out: DataOutputStream, type: String, data: ByteArray) {
        val typeBytes = type.toByteArray(Charsets.US_ASCII)
        out.writeInt(data.size)
        out.write(typeBytes)
        out.write(data)
        val crc = CRC32().apply {
            update(typeBytes)
            update(data)
        }
        out.writeInt(crc.value.toInt())
    }

    companion object {
        private const val CONSTANT_018_FRAG = """#version 300 es
precision highp float;
in vec2 vUv;
out vec4 fragColor;
void main() {
    fragColor = vec4(0.18, 0.18, 0.18, 1.0);
}
"""

        private const val NAN_CENTER_FRAG = """#version 300 es
precision highp float;
uniform float pZero;
in vec2 vUv;
out vec4 fragColor;
void main() {
    if (vUv.x >= 0.48 && vUv.x < 0.52 && vUv.y >= 0.48 && vUv.y < 0.52) {
        float nanVal = pZero / pZero;
        fragColor = vec4(nanVal, nanVal, nanVal, 1.0);
    } else {
        fragColor = vec4(0.5, 0.5, 0.5, 1.0);
    }
}
"""

        private const val WARM_COLOR_FRAG = """#version 300 es
precision highp float;
in vec2 vUv;
out vec4 fragColor;
void main() {
    fragColor = vec4(0.85, 0.42, 0.15, 1.0);
}
"""

        private const val TEXTURE_PASSTHROUGH_FRAG = """#version 300 es
precision highp float;
uniform sampler2D tTex;
in vec2 vUv;
out vec4 fragColor;
void main() {
    fragColor = vec4(texture(tTex, vUv).rgb, 1.0);
}
"""

        private const val ANIMATED_HDR_FRAG = """#version 300 es
precision highp float;
uniform float uTime;
uniform vec2 uResolution;
uniform int uQuality;
in vec2 vUv;
out vec4 fragColor;
void main() {
    vec2 p = vUv - 0.5;
    float r = length(p);
    float ring = exp(-abs(r - 0.25) * 32.0) * (2.0 + 0.5 * sin(uTime));
    fragColor = vec4(vec3(0.05) + vec3(1.0, 0.6, 0.2) * ring + float(uQuality) * 0.01, 1.0);
}
"""

        private const val REFLECTION_FRAG = """#version 300 es
precision highp float;
precision highp int;
uniform float uTime;
uniform vec3 pTint;
uniform bool pFlag;
uniform int pMode;
uniform sampler2D tNoise;
in vec2 vUv;
out vec4 fragColor;
void main() {
    vec3 s = texture(tNoise, vUv).rgb * pTint;
    float k = (pFlag && pMode >= 0) ? (1.0 + 0.01 * uTime) : 0.5;
    fragColor = vec4(s * k, 1.0);
}
"""
    }
}
