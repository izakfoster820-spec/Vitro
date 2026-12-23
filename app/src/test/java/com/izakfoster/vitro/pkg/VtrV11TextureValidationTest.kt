package com.izakfoster.vitro.pkg

import com.izakfoster.vitro.pkg.model.TextureColorSpace
import com.izakfoster.vitro.pkg.model.TextureFilter
import com.izakfoster.vitro.pkg.model.TextureSpec
import com.izakfoster.vitro.pkg.model.TextureWrap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipFile

class VtrV11TextureValidationTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun slotManifestAcceptsAssetsAndTexturesWithOptionalFilterAndWrapDefaults() {
        val manifestJson = """{
          "schema": 1,
          "id": "slot-tex-ok",
          "name": "Slot Textures",
          "version": "1.1.0",
          "textures": [
            { "slot": 0, "path": "assets/girl_open.webp" },
            { "slot": 3, "path": "textures/mask_layer.png", "filter": "nearest", "wrap": "repeat" }
          ]
        }"""
        val available = setOf("manifest.json", "scene.frag", "assets/girl_open.webp", "textures/mask_layer.png")
        val res = ManifestValidator.validate(manifestJson.toByteArray(Charsets.UTF_8), available)
        assertTrue("Expected valid slot manifest, got $res", res is ManifestValidationResult.Valid)
        val manifest = (res as ManifestValidationResult.Valid).manifest
        assertEquals(2, manifest.textures.size)

        val t0 = manifest.textures[0]
        assertTrue(t0.isSlotBased)
        assertEquals(0, t0.slot)
        assertEquals("uTex0", t0.resolvedUniform)
        assertEquals("uTex0Size", t0.resolvedSizeUniform)
        assertEquals("assets/girl_open.webp", t0.resolvedPath)
        assertEquals(TextureFilter.LINEAR, t0.filter)
        assertEquals(TextureWrap.CLAMP, t0.wrap)
        assertEquals(TextureColorSpace.SRGB, t0.colorSpace)
        assertEquals(false, t0.resolvedMipmaps)

        val t1 = manifest.textures[1]
        assertEquals(3, t1.slot)
        assertEquals(TextureFilter.NEAREST, t1.filter)
        assertEquals(TextureWrap.REPEAT, t1.wrap)
    }

    @Test
    fun slotManifestRejectsOutOfRangeDuplicateMixedAndTraversalPaths() {
        fun assertCode(json: String, expectedCode: String, available: Set<String>? = null) {
            val res = ManifestValidator.validate(json.toByteArray(Charsets.UTF_8), available)
            assertTrue("Expected Invalid($expectedCode), got $res", res is ManifestValidationResult.Invalid)
            assertEquals(expectedCode, (res as ManifestValidationResult.Invalid).error.code)
        }

        // Slot 4 out of 0..3
        assertCode(
            """{"schema":1,"id":"bad-slot","name":"Bad","version":"1.0","textures":[{"slot":4,"path":"assets/a.webp"}]}""",
            "E209",
        )
        // Duplicate slot
        assertCode(
            """{"schema":1,"id":"dup-slot","name":"Dup","version":"1.0","textures":[
                {"slot":1,"path":"assets/a.webp"},
                {"slot":1,"path":"assets/b.webp"}
            ]}""",
            "E209",
        )
        // More than 4 slot textures
        assertCode(
            """{"schema":1,"id":"too-many","name":"Many","version":"1.0","textures":[
                {"slot":0,"path":"assets/a.webp"},
                {"slot":1,"path":"assets/b.webp"},
                {"slot":2,"path":"assets/c.webp"},
                {"slot":3,"path":"assets/d.webp"},
                {"slot":0,"path":"assets/e.webp"}
            ]}""",
            "E209",
        )
        // Mixed slot and legacy schemas
        assertCode(
            """{"schema":1,"id":"mix-mode","name":"Mix","version":"1.0","textures":[
                {"slot":0,"path":"assets/a.webp"},
                {"uniform":"tNoise","file":"textures/n.png","colorSpace":"linear"}
            ]}""",
            "E209",
        )
        // Path traversal in manifest
        assertCode(
            """{"schema":1,"id":"trav-dot","name":"Trav","version":"1.0","textures":[{"slot":0,"path":"assets/../secret.png"}]}""",
            "E209",
        )
        assertCode(
            """{"schema":1,"id":"trav-abs","name":"Abs","version":"1.0","textures":[{"slot":0,"path":"/etc/passwd.png"}]}""",
            "E209",
        )
        assertCode(
            """{"schema":1,"id":"trav-bs","name":"Bs","version":"1.0","textures":[{"slot":0,"path":"assets\\a.webp"}]}""",
            "E209",
        )
        // Missing file in archive
        assertCode(
            """{"schema":1,"id":"miss-file","name":"Miss","version":"1.0","textures":[{"slot":0,"path":"assets/missing.webp"}]}""",
            "E209",
            available = setOf("manifest.json", "scene.frag"),
        )
        // Unknown key
        assertCode(
            """{"schema":1,"id":"unk-key","name":"Unk","version":"1.0","textures":[{"slot":0,"path":"assets/a.webp","extra":1}]}""",
            "E202",
        )
    }

    @Test
    fun archiveReaderAllowsAssetsWebpAndBlocksTraversal() {
        val dir = tempFolder.newFolder("v11_arch")
        val okZip = VtrFixtureBuilder.buildCustomZip(
            File(dir, "ok.vtr"),
            mapOf(
                "manifest.json" to """{"schema":1,"id":"v11-ok","name":"V11","version":"1.1.0","textures":[{"slot":0,"path":"assets/art.webp"}]}""".toByteArray(),
                "scene.frag" to "#version 300 es\nprecision highp float;\nuniform sampler2D uTex0;\nuniform vec2 uTex0Size;\nin vec2 vUv;\nout vec4 fragColor;\nvoid main(){ fragColor = vec4(texture(uTex0, vUv).rgb + vec3(uTex0Size.x * 0.0), 1.0); }\n".toByteArray(),
                "assets/art.webp" to createVp8xWebpHeader(64, 64),
            ),
        )
        val okRes = VtrArchiveReader.extract(okZip, File(dir, "ok_out"))
        assertTrue("Expected ok.vtr extract success, got $okRes", okRes is ArchiveExtractResult.Success)
        assertTrue("assets/art.webp" in (okRes as ArchiveExtractResult.Success).extractedFiles)

        val badZip = VtrFixtureBuilder.buildCustomZip(
            File(dir, "bad.vtr"),
            mapOf(
                "manifest.json" to "{}".toByteArray(),
                "scene.frag" to "".toByteArray(),
                "assets/../evil.webp" to createVp8xWebpHeader(8, 8),
            ),
        )
        val badRes = VtrArchiveReader.extract(badZip, File(dir, "bad_out"))
        assertTrue(badRes is ArchiveExtractResult.Error)
        assertEquals("E105", (badRes as ArchiveExtractResult.Error).error.code)
    }

    @Test
    fun textureBoundsEnforces2048LimitWebpHeadersPathSafetyAndFourSlotBudget() {
        val dir = tempFolder.newFolder("v11_bounds")
        val assetsDir = File(dir, "assets").apply { mkdirs() }

        File(assetsDir, "ok_2048.webp").writeBytes(createVp8xWebpHeader(2048, 2048))
        File(assetsDir, "ok_vp8l.webp").writeBytes(createVp8lWebpHeader(1024, 512))
        File(assetsDir, "over_2049.png").writeBytes(VtrFixtureBuilder.createSolidPng(2049, 16, 1, 2, 3, 255))

        // 4 x 2048x2048 RGBA8 without mipmaps = 64 MiB exactly -> passes!
        val fourSlots = (0..3).map { slot ->
            TextureSpec(slot = slot, path = "assets/ok_2048.webp")
        }
        val fourRes = TextureBoundsValidator.validate(fourSlots, dir, maxTextureSize = 4096)
        assertTrue("Expected 4 x 2048x2048 non-mipmapped to fit in 64 MiB, got $fourRes", fourRes is TextureBoundsResult.Valid)
        assertEquals(64L * 1024L * 1024L, (fourRes as TextureBoundsResult.Valid).totalEstimatedBytes)

        // With mipmaps enabled, 4 x 2048x2048 exceeds 64 MiB -> E602.
        val fourMipSlots = (0..3).map { slot ->
            TextureSpec(slot = slot, path = "assets/ok_2048.webp", mipmaps = true)
        }
        val mipRes = TextureBoundsValidator.validate(fourMipSlots, dir, maxTextureSize = 4096)
        assertEquals("E602", (mipRes as TextureBoundsResult.Invalid).error.code)

        // VP8L header parses cleanly.
        val vp8lRes = TextureBoundsValidator.validate(listOf(TextureSpec(slot = 0, path = "assets/ok_vp8l.webp")), dir)
        assertTrue(vp8lRes is TextureBoundsResult.Valid)

        // 2049x16 exceeds 2048 cap even when device supports 4096 -> E601.
        val overRes = TextureBoundsValidator.validate(listOf(TextureSpec(slot = 0, path = "assets/over_2049.png")), dir, maxTextureSize = 4096)
        assertEquals("E601", (overRes as TextureBoundsResult.Invalid).error.code)

        // Path traversal rejected by resolveSafeTextureFile and validate().
        assertNull(TextureBoundsValidator.resolveSafeTextureFile(dir, "../outside.png"))
        assertNull(TextureBoundsValidator.resolveSafeTextureFile(dir, "assets/../ok_2048.webp"))
        assertNull(TextureBoundsValidator.resolveSafeTextureFile(dir, "/abs/path.png"))
        assertNull(TextureBoundsValidator.resolveSafeTextureFile(dir, "assets\\ok_2048.webp"))
        val travRes = TextureBoundsValidator.validate(listOf(TextureSpec(slot = 0, path = "assets/../ok_2048.webp")), dir)
        assertEquals("E603", (travRes as TextureBoundsResult.Invalid).error.code)
    }

    @Test
    fun uniformReflectionValidatesNewEngineUniformsAndSlotTexturesWithoutW510() {
        val manifestJson = """{
          "schema": 1,
          "id": "reflect-v11",
          "name": "Reflect V11",
          "version": "1.1.0",
          "textures": [
            { "slot": 0, "path": "assets/a.webp" },
            { "slot": 2, "path": "assets/b.webp" }
          ]
        }"""
        val manifest = (ManifestValidator.validate(manifestJson.toByteArray()) as ManifestValidationResult.Valid).manifest

        // Shader uses uScreenOnTime, uPhysics, uTex0, uTex0Size, and ignores declared slot 2 -> zero W510 warnings!
        val okRes = UniformReflectionValidator.validate(
            manifest,
            listOf(
                ReflectedUniform("uScreenOnTime", GlTypes.GL_FLOAT),
                ReflectedUniform("uPhysics", GlTypes.GL_FLOAT_VEC2),
                ReflectedUniform("uTex0", GlTypes.GL_SAMPLER_2D),
                ReflectedUniform("uTex0Size", GlTypes.GL_FLOAT_VEC2),
            ),
        )
        assertTrue("Expected valid reflection, got $okRes", okRes is ReflectionValidationResult.Valid)
        assertTrue(
            "Slot textures must never trigger W510 warnings, got ${(okRes as ReflectionValidationResult.Valid).warnings}",
            okRes.warnings.isEmpty(),
        )

        // Shader uses undeclared slot 1 -> E502.
        val undeclaredTex = UniformReflectionValidator.validate(
            manifest,
            listOf(ReflectedUniform("uTex1", GlTypes.GL_SAMPLER_2D)),
        )
        assertEquals("E502", (undeclaredTex as ReflectionValidationResult.Invalid).error.code)

        val undeclaredSize = UniformReflectionValidator.validate(
            manifest,
            listOf(ReflectedUniform("uTex3Size", GlTypes.GL_FLOAT_VEC2)),
        )
        assertEquals("E502", (undeclaredSize as ReflectionValidationResult.Invalid).error.code)

        // Wrong types for new uniforms -> E501.
        assertEquals(
            "E501",
            (UniformReflectionValidator.validate(manifest, listOf(ReflectedUniform("uScreenOnTime", GlTypes.GL_FLOAT_VEC2))) as ReflectionValidationResult.Invalid).error.code,
        )
        assertEquals(
            "E501",
            (UniformReflectionValidator.validate(manifest, listOf(ReflectedUniform("uPhysics", GlTypes.GL_FLOAT))) as ReflectionValidationResult.Invalid).error.code,
        )
        assertEquals(
            "E501",
            (UniformReflectionValidator.validate(manifest, listOf(ReflectedUniform("uTex0", GlTypes.GL_FLOAT))) as ReflectionValidationResult.Invalid).error.code,
        )
        assertEquals(
            "E501",
            (UniformReflectionValidator.validate(manifest, listOf(ReflectedUniform("uTex0Size", GlTypes.GL_FLOAT))) as ReflectionValidationResult.Invalid).error.code,
        )
    }

    @Test
    fun existingEventHorizonV1PackageRemainsFullyCompatible() {
        val vtr = listOf(
            File("../samples/event-horizon/event-horizon.vtr"),
            File("samples/event-horizon/event-horizon.vtr"),
        ).firstOrNull { it.isFile }
        assertNotNull("Expected samples/event-horizon/event-horizon.vtr to exist", vtr)

        val staging = tempFolder.newFolder("eh_compat")
        val extracted = VtrArchiveReader.extract(vtr!!, staging)
        assertTrue("Expected event-horizon.vtr extraction to succeed, got $extracted", extracted is ArchiveExtractResult.Success)
        val manifestBytes = File(staging, "manifest.json").readBytes()
        val manifestRes = ManifestValidator.validate(manifestBytes, (extracted as ArchiveExtractResult.Success).extractedFiles)
        assertTrue("Expected event-horizon manifest to validate, got $manifestRes", manifestRes is ManifestValidationResult.Valid)
        val fragRes = ShaderSourceRules.validate(File(staging, "scene.frag").readBytes())
        assertTrue("Expected event-horizon scene.frag to validate, got $fragRes", fragRes is SourceValidationResult.Valid)
        val entries = ZipFile(vtr).use { it.entries().toList().map { e -> e.name } }
        assertTrue(entries.contains("manifest.json") && entries.contains("scene.frag"))
    }

    private fun createVp8xWebpHeader(width: Int, height: Int): ByteArray {
        val out = ByteArrayOutputStream()
        out.write("RIFF".toByteArray(Charsets.US_ASCII))
        out.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(22).array())
        out.write("WEBP".toByteArray(Charsets.US_ASCII))
        out.write("VP8X".toByteArray(Charsets.US_ASCII))
        out.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(10).array())
        out.write(byteArrayOf(0, 0, 0, 0)) // flags
        val wMinus1 = width - 1
        val hMinus1 = height - 1
        out.write(byteArrayOf((wMinus1 and 0xFF).toByte(), ((wMinus1 ushr 8) and 0xFF).toByte(), ((wMinus1 ushr 16) and 0xFF).toByte()))
        out.write(byteArrayOf((hMinus1 and 0xFF).toByte(), ((hMinus1 ushr 8) and 0xFF).toByte(), ((hMinus1 ushr 16) and 0xFF).toByte()))
        out.write(ByteArray(4))
        return out.toByteArray()
    }

    private fun createVp8lWebpHeader(width: Int, height: Int): ByteArray {
        val bits = ((width - 1) and 0x3FFF) or (((height - 1) and 0x3FFF) shl 14)
        val baos = ByteArrayOutputStream()
        val dos = DataOutputStream(baos)
        dos.writeBytes("RIFF")
        dos.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(20).array())
        dos.writeBytes("WEBP")
        dos.writeBytes("VP8L")
        dos.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(8).array())
        dos.writeByte(0x2F)
        dos.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(bits).array())
        dos.write(ByteArray(4))
        return baos.toByteArray()
    }
}
