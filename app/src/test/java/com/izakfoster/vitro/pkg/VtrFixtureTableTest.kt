package com.izakfoster.vitro.pkg

import com.izakfoster.vitro.pkg.model.Stage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Table-driven JVM verification gate for all 25 Strike 2 `.vtr` fixtures (§Stage 3 -> Strike 2)
 * plus targeted edge-case checks for archive security, strict JSON paths, GLSL source rules,
 * uniform reflection, and texture header/memory budgets.
 */
class VtrFixtureTableTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private data class FixtureExpectation(
        val name: String,
        val expectedErrorCode: String?,
        val expectedStage: Stage? = null,
        val expectedWarningCode: String? = null,
        val expectedJsonPathSubstring: String? = null,
    )

    @Test
    fun allBlueprintFixturesProduceExactExpectedCodes() {
        val cases = listOf(
            FixtureExpectation("valid_min", expectedErrorCode = null),
            FixtureExpectation("valid_full", expectedErrorCode = null),
            FixtureExpectation("bad_json", expectedErrorCode = "E200", expectedStage = Stage.MANIFEST),
            FixtureExpectation(
                "unknown_key",
                expectedErrorCode = "E202",
                expectedStage = Stage.MANIFEST,
                expectedJsonPathSubstring = "params[0].defualt",
            ),
            FixtureExpectation(
                "bad_id",
                expectedErrorCode = "E204",
                expectedStage = Stage.MANIFEST,
                expectedJsonPathSubstring = "id",
            ),
            FixtureExpectation(
                "default_out_of_range",
                expectedErrorCode = "E206",
                expectedStage = Stage.MANIFEST,
                expectedJsonPathSubstring = "params[0].default",
            ),
            FixtureExpectation(
                "enum_default_missing",
                expectedErrorCode = "E207",
                expectedStage = Stage.MANIFEST,
                expectedJsonPathSubstring = "params[0].default",
            ),
            FixtureExpectation(
                "preset_unknown_param",
                expectedErrorCode = "E208",
                expectedStage = Stage.MANIFEST,
                expectedJsonPathSubstring = "presets[0].values.pDoesNotExist",
            ),
            // Schema 2 is now supported in Stage 2.4; schema_2 fixture's unknown key fails with E202.
            // Unsupported future schemas (schema > 2) reporting E201 first are covered in Schema2ValidationTest.
            FixtureExpectation(
                "schema_2",
                expectedErrorCode = "E202",
                expectedStage = Stage.MANIFEST,
                expectedJsonPathSubstring = "futureFeatureFlag",
            ),
            FixtureExpectation("no_version_line", expectedErrorCode = "E301", expectedStage = Stage.SOURCE),
            FixtureExpectation("has_extension", expectedErrorCode = "E303", expectedStage = Stage.SOURCE),
            // compile_error_line_12 passes archive/manifest/source; real GL compile checked in androidTest
            FixtureExpectation("compile_error_line_12", expectedErrorCode = null),
            FixtureExpectation("undeclared_uniform", expectedErrorCode = "E502", expectedStage = Stage.REFLECT),
            FixtureExpectation("type_mismatch_color_as_float", expectedErrorCode = "E503", expectedStage = Stage.REFLECT),
            FixtureExpectation("unused_param", expectedErrorCode = null, expectedWarningCode = "W510"),
            FixtureExpectation("zip_slip", expectedErrorCode = "E105", expectedStage = Stage.ARCHIVE),
            FixtureExpectation("abs_path", expectedErrorCode = "E105", expectedStage = Stage.ARCHIVE),
            FixtureExpectation("backslash_path", expectedErrorCode = "E105", expectedStage = Stage.ARCHIVE),
            FixtureExpectation("duplicate_entry", expectedErrorCode = "E106", expectedStage = Stage.ARCHIVE),
            FixtureExpectation("too_many_entries", expectedErrorCode = "E103", expectedStage = Stage.ARCHIVE),
            FixtureExpectation("zip_bomb_ratio", expectedErrorCode = "E107", expectedStage = Stage.ARCHIVE),
            FixtureExpectation("png_dimension_bomb", expectedErrorCode = "E601", expectedStage = Stage.TEXTURE),
            FixtureExpectation("texture_over_budget", expectedErrorCode = "E602", expectedStage = Stage.TEXTURE),
            FixtureExpectation("extra_file", expectedErrorCode = "E104", expectedStage = Stage.ARCHIVE),
            FixtureExpectation("macosx_junk", expectedErrorCode = null),
        )

        for (case in cases) {
            val vtrFile = File(tempFolder.newFolder("vtr_${case.name}"), "${case.name}.vtr")
            val stagingDir = tempFolder.newFolder("staging_${case.name}")
            VtrFixtureBuilder.buildFixture(case.name, vtrFile)

            val outcome = runPureJvmPipeline(vtrFile, stagingDir)

            if (case.expectedErrorCode != null) {
                val err = outcome.error
                assertNotNull("Fixture '${case.name}' expected ${case.expectedErrorCode} but succeeded", err)
                assertEquals("Fixture '${case.name}' error code", case.expectedErrorCode, err!!.code)
                if (case.expectedStage != null) {
                    assertEquals("Fixture '${case.name}' stage", case.expectedStage, err.stage)
                }
                if (case.expectedJsonPathSubstring != null) {
                    assertTrue(
                        "Fixture '${case.name}' message '${err.message}' / path '${err.jsonPath}' should contain '${case.expectedJsonPathSubstring}'",
                        err.message.contains(case.expectedJsonPathSubstring) ||
                            err.jsonPath == case.expectedJsonPathSubstring,
                    )
                }
            } else {
                assertNull(
                    "Fixture '${case.name}' expected success but failed with ${outcome.error}",
                    outcome.error,
                )
                if (case.expectedWarningCode != null) {
                    assertTrue(
                        "Fixture '${case.name}' expected warning ${case.expectedWarningCode}, got ${outcome.warnings}",
                        outcome.warnings.any { it.code == case.expectedWarningCode },
                    )
                } else {
                    assertTrue(
                        "Fixture '${case.name}' expected no warnings, got ${outcome.warnings}",
                        outcome.warnings.isEmpty(),
                    )
                }
            }
        }
    }

    @Test
    fun rejectsNormalizedDuplicateEntryAndCorruptNonZipArchive() {
        val dupFile = VtrFixtureBuilder.buildNormalizedDuplicateZip(
            File(tempFolder.newFolder("norm_dup"), "dup.vtr"),
        )
        val dupRes = VtrArchiveReader.extract(dupFile, tempFolder.newFolder("norm_dup_out"))
        assertTrue(dupRes is ArchiveExtractResult.Error)
        assertEquals("E106", (dupRes as ArchiveExtractResult.Error).error.code)

        val notAZip = File(tempFolder.newFolder("not_zip"), "fake.vtr").apply {
            writeText("definitely not a zip")
        }
        val corruptRes = VtrArchiveReader.extract(notAZip, tempFolder.newFolder("not_zip_out"))
        assertTrue(corruptRes is ArchiveExtractResult.Error)
        assertEquals("E100", (corruptRes as ArchiveExtractResult.Error).error.code)
    }

    @Test
    fun enforcesUncompressedByteCapE102AndMissingRequiredFilesE108() {
        // Test E102 via injected tight uncompressed cap
        val vtr = VtrFixtureBuilder.buildCustomZip(
            File(tempFolder.newFolder("e102"), "big.vtr"),
            mapOf(
                "manifest.json" to VtrFixtureBuilder.readFixtureResourceText("valid_min", "manifest.json").toByteArray(),
                "scene.frag" to VtrFixtureBuilder.readFixtureResourceText("valid_min", "scene.frag").toByteArray(),
                "textures/data.png" to ByteArray(4096) { (it * 31).toByte() },
            ),
        )
        val res102 = VtrArchiveReader.extract(
            archiveFile = vtr,
            destinationDir = tempFolder.newFolder("e102_out"),
            limits = ArchiveLimits(maxUncompressedBytes = 2048L),
        )
        assertTrue(res102 is ArchiveExtractResult.Error)
        assertEquals("E102", (res102 as ArchiveExtractResult.Error).error.code)

        // Test E108 when scene.frag is missing
        val missingFrag = VtrFixtureBuilder.buildCustomZip(
            File(tempFolder.newFolder("e108"), "missing.vtr"),
            mapOf("manifest.json" to VtrFixtureBuilder.readFixtureResourceText("valid_min", "manifest.json").toByteArray()),
        )
        val res108 = VtrArchiveReader.extract(missingFrag, tempFolder.newFolder("e108_out"))
        assertTrue(res108 is ArchiveExtractResult.Error)
        assertEquals("E108", (res108 as ArchiveExtractResult.Error).error.code)
    }

    @Test
    fun manifestValidatorEnforcesStrictTypesNumericLiteralsInvalidUtf8AndExactJsonPaths() {
        // Accepts integer JSON literal for float default/min/max/step and post.exposure
        val intFloatManifest = """{
          "schema": 1,
          "id": "int-floats",
          "name": "Int Floats",
          "version": "1.0.0",
          "post": { "exposure": 2, "bloom": { "threshold": 1, "knee": 0, "intensity": 1, "radius": 1 } },
          "params": [
            { "id": "pGain", "type": "float", "label": "Gain", "default": 1, "min": 0, "max": 4, "step": 1 }
          ]
        }"""
        val okRes = ManifestValidator.validate(intFloatManifest.toByteArray(Charsets.UTF_8))
        assertTrue("Expected integer literals for float params to succeed: $okRes", okRes is ManifestValidationResult.Valid)

        // Rejects string "true" for bool param with exact path params[0].default
        val stringBoolManifest = """{
          "schema": 1,
          "id": "str-bool",
          "name": "Str Bool",
          "version": "1.0.0",
          "params": [
            { "id": "pFlag", "type": "bool", "label": "Flag", "default": "true" }
          ]
        }"""
        val boolRes = ManifestValidator.validate(stringBoolManifest.toByteArray(Charsets.UTF_8))
        assertTrue(boolRes is ManifestValidationResult.Invalid)
        val boolErr = (boolRes as ManifestValidationResult.Invalid).error
        assertEquals("E206", boolErr.code)
        assertEquals("params[0].default", boolErr.jsonPath)

        // Rejects string "1.0" for float param
        val stringFloatManifest = """{
          "schema": 1,
          "id": "str-float",
          "name": "Str Float",
          "version": "1.0.0",
          "params": [
            { "id": "pGain", "type": "float", "label": "Gain", "default": "1.0", "min": 0.0, "max": 2.0 }
          ]
        }"""
        val floatRes = ManifestValidator.validate(stringFloatManifest.toByteArray(Charsets.UTF_8))
        assertEquals("E206", (floatRes as ManifestValidationResult.Invalid).error.code)
        assertEquals("params[0].default", floatRes.error.jsonPath)

        // Rejects overflowing float literal (1e40 -> Infinity)
        val infManifest = """{
          "schema": 1,
          "id": "inf-float",
          "name": "Inf Float",
          "version": "1.0.0",
          "post": { "exposure": 1e40 }
        }"""
        val infRes = ManifestValidator.validate(infManifest.toByteArray(Charsets.UTF_8))
        assertEquals("E205", (infRes as ManifestValidationResult.Invalid).error.code)
        assertEquals("post.exposure", infRes.error.jsonPath)

        // Rejects invalid UTF-8 and > 64 KB manifest with E203
        val badUtf8 = byteArrayOf(0x7B, 0xFF.toByte(), 0xFE.toByte(), 0x7D)
        val utf8Res = ManifestValidator.validate(badUtf8)
        assertEquals("E203", (utf8Res as ManifestValidationResult.Invalid).error.code)

        val hugeManifest = ByteArray(65 * 1024) { ' '.code.toByte() }
        val hugeRes = ManifestValidator.validate(hugeManifest)
        assertEquals("E203", (hugeRes as ManifestValidationResult.Invalid).error.code)
    }

    @Test
    fun shaderSourceRulesCatchesSecondVersionOversizeAndMultipleFragmentOutsWithoutFalsePositives() {
        val secondVersion = """#version 300 es
precision highp float;
#version 300 es
out vec4 fragColor;
void main() { fragColor = vec4(1.0); }
"""
        val res302 = ShaderSourceRules.validate(secondVersion.toByteArray())
        assertEquals("E302", (res302 as SourceValidationResult.Invalid).error.code)
        assertEquals(3, res302.error.line)

        // > 128 KB source -> E304
        val huge = "#version 300 es\n" + "a".repeat(130 * 1024)
        val res304 = ShaderSourceRules.validate(huge.toByteArray())
        assertEquals("E304", (res304 as SourceValidationResult.Invalid).error.code)

        // Multiple fragment out declarations -> E504
        val multiOut = """#version 300 es
precision highp float;
out vec4 fragColor;
layout(location = 1) out vec4 extraColor;
void main() { fragColor = vec4(1.0); extraColor = vec4(0.0); }
"""
        val resMulti = ShaderSourceRules.validate(multiOut.toByteArray())
        assertEquals("E504", (resMulti as SourceValidationResult.Invalid).error.code)
        assertEquals(Stage.REFLECT, resMulti.error.stage)

        // Comma-separated multiple fragment outs -> E504
        val commaOut = """#version 300 es
precision highp float;
out vec4 fragColor, otherOut;
void main() { fragColor = vec4(1.0); otherOut = vec4(0.0); }
"""
        assertEquals("E504", (ShaderSourceRules.validate(commaOut.toByteArray()) as SourceValidationResult.Invalid).error.code)

        // Missing fragment output -> E504
        val missingOut = """#version 300 es
precision highp float;
void main() { }
"""
        assertEquals("E504", (ShaderSourceRules.validate(missingOut.toByteArray()) as SourceValidationResult.Invalid).error.code)

        // Wrong fragment output name -> E504
        val wrongNameOut = """#version 300 es
precision highp float;
out vec4 otherColor;
void main() { otherColor = vec4(1.0); }
"""
        assertEquals("E504", (ShaderSourceRules.validate(wrongNameOut.toByteArray()) as SourceValidationResult.Invalid).error.code)

        // Non-zero explicit layout(location = 1) -> E504
        val wrongLocationOut = """#version 300 es
precision highp float;
layout(location = 1) out vec4 fragColor;
void main() { fragColor = vec4(1.0); }
"""
        assertEquals("E504", (ShaderSourceRules.validate(wrongLocationOut.toByteArray()) as SourceValidationResult.Invalid).error.code)

        // GlValidator bypasses glGetFragDataLocation ONLY for Android Emulator OpenGL ES Translator
        assertTrue(GlValidator.shouldSkipFragDataLocationQuery("Android Emulator OpenGL ES Translator (Google SwiftShader)"))
        assertTrue(!GlValidator.shouldSkipFragDataLocationQuery("Adreno (TM) 750"))
        assertTrue(!GlValidator.shouldSkipFragDataLocationQuery("Mali-G720-Immortalis MC12"))
        assertTrue(!GlValidator.shouldSkipFragDataLocationQuery("PowerVR Rogue GE8320"))
        assertTrue(!GlValidator.shouldSkipFragDataLocationQuery("Google SwiftShader"))

        // Comments, function `out` params, `inout`, and identifiers containing `out` MUST PASS
        val trickyValid = """#version 300 es
precision highp float;
// out vec4 commentedOut;
/*
   #extension GL_OES_fake : enable
   #version 310 es
   out vec4 blockCommentedOut;
*/
void raymarch(vec3 ro, vec3 rd, out vec3 hitPos, inout float dist);
void raymarch(vec3 ro, vec3 rd, out vec3 hitPos, inout float dist) {
    vec3 outColor = ro + rd * dist;
    hitPos = outColor;
}
layout(location = 0) out vec4 fragColor;
void main() {
    vec3 hit;
    float d = 1.0;
    raymarch(vec3(0.0), vec3(0.0, 0.0, 1.0), hit, d);
    fragColor = vec4(hit, 1.0);
}
"""
        assertTrue(
            "Expected comments and function `out` params to pass cleanly",
            ShaderSourceRules.validate(trickyValid.toByteArray()) is SourceValidationResult.Valid,
        )
    }

    @Test
    fun uniformReflectionValidatorCatchesBadEngineUniformAndUniformArrays() {
        val manifest = (ManifestValidator.validate(
            VtrFixtureBuilder.readFixtureResourceText("valid_min", "manifest.json").toByteArray(),
        ) as ManifestValidationResult.Valid).manifest

        // Unknown engine uniform uBogus -> E501
        val badName = UniformReflectionValidator.validate(
            manifest,
            listOf(ReflectedUniform(name = "uBogus", glType = GlTypes.GL_FLOAT)),
        )
        assertEquals("E501", (badName as ReflectionValidationResult.Invalid).error.code)

        // Engine uniform uTime with wrong type vec2 -> E501
        val badType = UniformReflectionValidator.validate(
            manifest,
            listOf(ReflectedUniform(name = "uTime", glType = GlTypes.GL_FLOAT_VEC2)),
        )
        assertEquals("E501", (badType as ReflectionValidationResult.Invalid).error.code)

        // Unprefixed uniform foo -> E502
        val unprefixed = UniformReflectionValidator.validate(
            manifest,
            listOf(ReflectedUniform(name = "foo", glType = GlTypes.GL_FLOAT)),
        )
        assertEquals("E502", (unprefixed as ReflectionValidationResult.Invalid).error.code)
    }

    @Test
    fun textureBoundsValidatorRejects16BitPngAndNonPngOrWebpFilesWithE603() {
        val dir = tempFolder.newFolder("tex_e603")
        val texDir = File(dir, "textures").apply { mkdirs() }
        File(texDir, "sixteen.png").writeBytes(
            VtrFixtureBuilder.createSolidPng(8, 8, 128, 128, 128, 255, bitDepth = 16),
        )
        File(texDir, "fake_jpg.png").writeBytes(
            byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0, 16),
        )

        val spec16 = com.izakfoster.vitro.pkg.model.TextureSpec(
            uniform = "tSixteen",
            file = "textures/sixteen.png",
            colorSpace = com.izakfoster.vitro.pkg.model.TextureColorSpace.LINEAR,
        )
        val res16 = TextureBoundsValidator.validate(listOf(spec16), dir, maxTextureSize = 4096)
        assertEquals("E603", (res16 as TextureBoundsResult.Invalid).error.code)

        val specJpg = com.izakfoster.vitro.pkg.model.TextureSpec(
            uniform = "tFake",
            file = "textures/fake_jpg.png",
            colorSpace = com.izakfoster.vitro.pkg.model.TextureColorSpace.SRGB,
        )
        val resJpg = TextureBoundsValidator.validate(listOf(specJpg), dir, maxTextureSize = 4096)
        assertEquals("E603", (resJpg as TextureBoundsResult.Invalid).error.code)
    }

    private data class PurePipelineOutcome(
        val error: com.izakfoster.vitro.pkg.model.ImportError?,
        val warnings: List<com.izakfoster.vitro.pkg.model.ImportWarning>,
    )

    private fun runPureJvmPipeline(vtrFile: File, stagingDir: File): PurePipelineOutcome {
        val extracted = when (val r = VtrArchiveReader.extract(vtrFile, stagingDir)) {
            is ArchiveExtractResult.Success -> r
            is ArchiveExtractResult.Error -> return PurePipelineOutcome(r.error, emptyList())
        }
        val manifest = when (
            val r = ManifestValidator.validate(
                File(stagingDir, "manifest.json").readBytes(),
                availableFiles = extracted.extractedFiles,
            )
        ) {
            is ManifestValidationResult.Valid -> r.manifest
            is ManifestValidationResult.Invalid -> return PurePipelineOutcome(r.error, emptyList())
        }
        val source = when (val r = ShaderSourceRules.validate(File(stagingDir, "scene.frag").readBytes())) {
            is SourceValidationResult.Valid -> r.source
            is SourceValidationResult.Invalid -> return PurePipelineOutcome(r.error, emptyList())
        }
        val reflectedUniforms = extractDeclaredUniformsForJvmTest(source)
        val warnings = when (val r = UniformReflectionValidator.validate(manifest, reflectedUniforms)) {
            is ReflectionValidationResult.Valid -> r.warnings
            is ReflectionValidationResult.Invalid -> return PurePipelineOutcome(r.error, emptyList())
        }
        when (val r = TextureBoundsValidator.validate(manifest.textures, stagingDir, maxTextureSize = 4096)) {
            is TextureBoundsResult.Valid -> Unit
            is TextureBoundsResult.Invalid -> return PurePipelineOutcome(r.error, warnings)
        }
        return PurePipelineOutcome(null, warnings)
    }

    /**
     * Test-only GLSL uniform declaration extractor to drive [UniformReflectionValidator] on JVM
     * (production reflection always uses real `GLES30.glGetActiveUniform` inside `GlValidator`).
     */
    private fun extractDeclaredUniformsForJvmTest(source: String): List<ReflectedUniform> {
        val regex = Regex("""\buniform\s+(?:highp|mediump|lowp\s+)?(float|vec2|vec3|vec4|int|bool|sampler2D)\s+([A-Za-z_][A-Za-z0-9_]*)\s*;""")
        val stripped = ShaderSourceRules.stripCommentsPreservingLines(source)
        return regex.findAll(stripped).map { m ->
            val type = when (m.groupValues[1]) {
                "float" -> GlTypes.GL_FLOAT
                "vec2" -> GlTypes.GL_FLOAT_VEC2
                "vec3" -> GlTypes.GL_FLOAT_VEC3
                "vec4" -> GlTypes.GL_FLOAT_VEC4
                "int" -> GlTypes.GL_INT
                "bool" -> GlTypes.GL_BOOL
                "sampler2D" -> GlTypes.GL_SAMPLER_2D
                else -> 0
            }
            ReflectedUniform(name = m.groupValues[2], glType = type)
        }.toList()
    }
}
