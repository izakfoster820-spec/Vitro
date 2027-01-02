package com.izakfoster.vitro.pkg

import com.izakfoster.vitro.core.VitroPaths
import com.izakfoster.vitro.pkg.model.ImportError
import com.izakfoster.vitro.pkg.model.ImportWarning
import com.izakfoster.vitro.pkg.model.Manifest
import com.izakfoster.vitro.pkg.model.QualityMode
import com.izakfoster.vitro.pkg.model.RenderPathId
import com.izakfoster.vitro.pkg.model.SceneQuality
import com.izakfoster.vitro.pkg.model.Stage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class Schema2ValidationTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun validSchema2SpikeArchivePassesValidationImportAndLoadsBothPaths() {
        val vtr = buildSchema2SpikeZip(File(tempFolder.newFolder("s2_valid"), "schema2-spike.vtr"))
        val staging = tempFolder.newFolder("s2_staging")

        val extracted = VtrArchiveReader.extract(vtr, staging)
        assertTrue("Expected extraction success, got $extracted", extracted is ArchiveExtractResult.Success)
        val extractedFiles = (extracted as ArchiveExtractResult.Success).extractedFiles
        assertTrue("manifest.json" in extractedFiles)
        assertTrue("paths/high.frag" in extractedFiles)
        assertTrue("paths/lite.frag" in extractedFiles)

        val manifestRes = ManifestValidator.validate(File(staging, "manifest.json").readBytes(), extractedFiles)
        assertTrue("Expected valid schema 2 manifest, got $manifestRes", manifestRes is ManifestValidationResult.Valid)
        val manifest = (manifestRes as ManifestValidationResult.Valid).manifest
        assertEquals(2, manifest.schema)
        assertEquals("paths/high.frag", manifest.paths?.high?.shader)
        assertEquals("paths/lite.frag", manifest.paths?.lite?.shader)

        for (shaderPath in listOf("paths/high.frag", "paths/lite.frag")) {
            val sourceRes = ShaderSourceRules.validate(File(staging, shaderPath).readBytes(), fileName = shaderPath)
            assertTrue("Expected valid shader $shaderPath, got $sourceRes", sourceRes is SourceValidationResult.Valid)
            val reflected = extractDeclaredUniforms((sourceRes as SourceValidationResult.Valid).source)
            val reflRes = UniformReflectionValidator.validate(manifest, reflected, fileName = shaderPath)
            assertTrue("Expected valid reflection for $shaderPath, got $reflRes", reflRes is ReflectionValidationResult.Valid)
            assertTrue((reflRes as ReflectionValidationResult.Valid).warnings.isEmpty())
        }

        val paths = createTestPaths("s2_store")
        val store = PackageStore(paths)
        val validatedCalls = mutableListOf<Pair<String, String>>()
        val importer = PackageImporter(
            paths = paths,
            store = store,
            shaderValidator = object : ShaderValidator {
                override fun validate(manifest: Manifest, fragSource: String, stagingDir: File): ShaderValidationOutcome =
                    validate(manifest, fragSource, stagingDir, "scene.frag")

                override fun validate(
                    manifest: Manifest,
                    fragSource: String,
                    stagingDir: File,
                    shaderFileName: String,
                ): ShaderValidationOutcome {
                    validatedCalls.add(shaderFileName to fragSource)
                    val warnings = if (shaderFileName == "paths/lite.frag") {
                        listOf(ImportWarning("W711", Stage.TRIAL, "Slow frame", file = shaderFileName))
                    } else {
                        emptyList()
                    }
                    return ShaderValidationOutcome.Valid(warnings, 2.0, false)
                }
            },
        )
        val importRes = importer.importArchive(vtr)
        assertTrue("Expected import success, got $importRes", importRes is ImportResult.Installed)
        val installed = importRes as ImportResult.Installed
        assertEquals(
            listOf(
                "paths/high.frag" to File(staging, "paths/high.frag").readText(Charsets.UTF_8),
                "paths/lite.frag" to File(staging, "paths/lite.frag").readText(Charsets.UTF_8),
            ),
            validatedCalls,
        )
        assertEquals(listOf("paths/lite.frag"), installed.warnings.map { it.file })

        val multi = store.loadMultiPathPackage("schema2-spike")
        assertNotNull("Expected installed schema 2 package to load via loadMultiPathPackage", multi)
        assertEquals(setOf(RenderPathId.HIGH, RenderPathId.LITE), multi!!.paths.keys)
        assertEquals(QualityMode.PATH_OWNED, multi.paths.getValue(RenderPathId.HIGH).qualityMode)
        assertEquals(SceneQuality.HIGH, multi.paths.getValue(RenderPathId.HIGH).defaultSceneQuality)
        assertEquals(QualityMode.PATH_OWNED, multi.paths.getValue(RenderPathId.LITE).qualityMode)
        assertEquals(SceneQuality.LITE, multi.paths.getValue(RenderPathId.LITE).defaultSceneQuality)
        assertNull("Legacy loadPackage should return null without scene.frag", store.loadPackage("schema2-spike"))
        File(installed.installedPackage.directory, "scene.frag").writeText("// stray")
        assertNull("Legacy loadPackage must return null for schema 2 even if scene.frag exists", store.loadPackage("schema2-spike"))
    }

    @Test
    fun unsupportedSchemaVersionsFailWithE201BeforeUnknownKeyCheck() {
        val futureWithUnknown = """{
          "schema": 3,
          "id": "future-v3",
          "name": "Future V3",
          "version": "3.0.0",
          "unknownV3Key": true
        }"""
        val res3 = ManifestValidator.validate(futureWithUnknown.toByteArray(Charsets.UTF_8))
        assertTrue(res3 is ManifestValidationResult.Invalid)
        val err3 = (res3 as ManifestValidationResult.Invalid).error
        assertEquals("E201", err3.code)
        assertEquals("schema", err3.jsonPath)

        val schemaZero = """{
          "schema": 0,
          "id": "zero-schema",
          "name": "Zero",
          "version": "0.1.0",
          "unknownV0Key": true
        }"""
        val res0 = ManifestValidator.validate(schemaZero.toByteArray(Charsets.UTF_8))
        assertTrue(res0 is ManifestValidationResult.Invalid)
        val err0 = (res0 as ManifestValidationResult.Invalid).error
        assertEquals("E201", err0.code)
        assertEquals("schema", err0.jsonPath)

        val schemaNeg = """{
          "schema": -1,
          "id": "neg-schema",
          "name": "Negative",
          "version": "0.1.0",
          "unknownNegKey": true
        }"""
        val resNeg = ManifestValidator.validate(schemaNeg.toByteArray(Charsets.UTF_8))
        assertTrue(resNeg is ManifestValidationResult.Invalid)
        val errNeg = (resNeg as ManifestValidationResult.Invalid).error
        assertEquals("E201", errNeg.code)
        assertEquals("schema", errNeg.jsonPath)
    }

    @Test
    fun schema1StrictlyRejectsPathsKeyMissingSceneFragAndPathShaders() {
        val schema1WithPaths = """{
          "schema": 1,
          "id": "v1-with-paths",
          "name": "V1 Paths",
          "version": "1.0.0",
          "paths": {
            "high": { "shader": "paths/high.frag" },
            "lite": { "shader": "paths/lite.frag" }
          }
        }"""
        val resPathsKey = ManifestValidator.validate(schema1WithPaths.toByteArray(Charsets.UTF_8))
        assertTrue(resPathsKey is ManifestValidationResult.Invalid)
        assertEquals("E202", (resPathsKey as ManifestValidationResult.Invalid).error.code)
        assertEquals("paths", resPathsKey.error.jsonPath)

        val validV1 = """{
          "schema": 1,
          "id": "v1-valid",
          "name": "V1 Valid",
          "version": "1.0.0"
        }"""
        val missingScene = ManifestValidator.validate(
            validV1.toByteArray(Charsets.UTF_8),
            availableFiles = setOf("manifest.json", "paths/high.frag"),
        )
        assertTrue(missingScene is ManifestValidationResult.Invalid)
        assertEquals("E108", (missingScene as ManifestValidationResult.Invalid).error.code)
        assertEquals(Stage.ARCHIVE, missingScene.error.stage)

        val unexpectedPathFile = ManifestValidator.validate(
            validV1.toByteArray(Charsets.UTF_8),
            availableFiles = setOf("manifest.json", "scene.frag", "paths/high.frag"),
        )
        assertTrue(unexpectedPathFile is ManifestValidationResult.Invalid)
        assertEquals("E104", (unexpectedPathFile as ManifestValidationResult.Invalid).error.code)
        assertEquals("paths/high.frag", unexpectedPathFile.error.file)
    }

    @Test
    fun schema2RejectsInvalidPathsShapesTraversalMissingAndDuplicateShaders() {
        fun assertManifestError(json: String, code: String, jsonPath: String, available: Set<String>? = null) {
            val res = ManifestValidator.validate(json.toByteArray(Charsets.UTF_8), available)
            assertTrue("Expected $code at $jsonPath, got $res", res is ManifestValidationResult.Invalid)
            val err = (res as ManifestValidationResult.Invalid).error
            assertEquals(code, err.code)
            assertEquals(jsonPath, err.jsonPath)
        }

        val base = """"schema":2,"id":"bad-s2","name":"Bad S2","version":"1.0.0""""

        // Missing paths
        assertManifestError("{$base}", "E210", "paths")

        // Missing paths.lite
        assertManifestError("""{$base,"paths":{"high":{"shader":"paths/high.frag"}}}""", "E210", "paths.lite")

        // Unknown key inside paths
        assertManifestError(
            """{$base,"paths":{"high":{"shader":"paths/high.frag"},"lite":{"shader":"paths/lite.frag"},"ultra":{"shader":"paths/ultra.frag"}}}""",
            "E202",
            "paths.ultra",
        )

        // Unknown key inside paths.high
        assertManifestError(
            """{$base,"paths":{"high":{"shader":"paths/high.frag","minScale":0.5},"lite":{"shader":"paths/lite.frag"}}}""",
            "E202",
            "paths.high.minScale",
        )

        // Traversal / invalid shader path pattern
        assertManifestError(
            """{$base,"paths":{"high":{"shader":"../evil.frag"},"lite":{"shader":"paths/lite.frag"}}}""",
            "E210",
            "paths.high.shader",
        )
        assertManifestError(
            """{$base,"paths":{"high":{"shader":"scene.frag"},"lite":{"shader":"paths/lite.frag"}}}""",
            "E210",
            "paths.high.shader",
        )

        // Missing file in archive
        assertManifestError(
            """{$base,"paths":{"high":{"shader":"paths/high.frag"},"lite":{"shader":"paths/lite.frag"}}}""",
            "E210",
            "paths.lite.shader",
            available = setOf("manifest.json", "paths/high.frag"),
        )

        // Duplicate shader file between high and lite
        assertManifestError(
            """{$base,"paths":{"high":{"shader":"paths/same.frag"},"lite":{"shader":"paths/same.frag"}}}""",
            "E210",
            "paths.lite.shader",
            available = setOf("manifest.json", "paths/same.frag"),
        )
    }

    @Test
    fun schema2ImporterReportsInvalidLiteShaderFileName() {
        val manifestText = VtrFixtureBuilder.readFixtureResourceText("schema2_spike", "manifest.json")
        val highFrag = VtrFixtureBuilder.readFixtureResourceText("schema2_spike", "paths/high.frag")
        val badLiteFrag = "precision mediump float;\nout vec4 fragColor;\nvoid main(){ fragColor=vec4(1.0); }\n"
        val vtr = VtrFixtureBuilder.buildCustomZip(
            File(tempFolder.newFolder("s2_bad_lite"), "bad_lite.vtr"),
            mapOf(
                "manifest.json" to manifestText.toByteArray(Charsets.UTF_8),
                "paths/high.frag" to highFrag.toByteArray(Charsets.UTF_8),
                "paths/lite.frag" to badLiteFrag.toByteArray(Charsets.UTF_8),
            ),
        )

        val paths = createTestPaths("s2_bad_lite_store")
        val importer = PackageImporter(
            paths = paths,
            store = PackageStore(paths),
            shaderValidator = ShaderValidator { _, _, _ -> ShaderValidationOutcome.Valid(emptyList(), 2.0, false) },
        )
        val res = importer.importArchive(vtr)
        assertTrue("Expected import failure for invalid lite shader, got $res", res is ImportResult.Failed)
        val err = (res as ImportResult.Failed).error
        assertEquals("E301", err.code)
        assertEquals("paths/lite.frag", err.file)
    }

    @Test
    fun schema2RejectsUnexpectedSceneFragAndUndeclaredPathShaders() {
        val manifestText = VtrFixtureBuilder.readFixtureResourceText("schema2_spike", "manifest.json")
        val highFrag = VtrFixtureBuilder.readFixtureResourceText("schema2_spike", "paths/high.frag")
        val liteFrag = VtrFixtureBuilder.readFixtureResourceText("schema2_spike", "paths/lite.frag")

        // ManifestValidator direct checks
        val withScene = ManifestValidator.validate(
            manifestText.toByteArray(Charsets.UTF_8),
            availableFiles = setOf("manifest.json", "paths/high.frag", "paths/lite.frag", "scene.frag"),
        )
        assertTrue("Expected E104 for scene.frag in schema 2, got $withScene", withScene is ManifestValidationResult.Invalid)
        val sceneErr = (withScene as ManifestValidationResult.Invalid).error
        assertEquals("E104", sceneErr.code)
        assertEquals(Stage.ARCHIVE, sceneErr.stage)
        assertEquals("scene.frag", sceneErr.file)

        val withExtra = ManifestValidator.validate(
            manifestText.toByteArray(Charsets.UTF_8),
            availableFiles = setOf("manifest.json", "paths/high.frag", "paths/lite.frag", "paths/extra.frag"),
        )
        assertTrue("Expected E104 for undeclared paths/extra.frag, got $withExtra", withExtra is ManifestValidationResult.Invalid)
        val extraErr = (withExtra as ManifestValidationResult.Invalid).error
        assertEquals("E104", extraErr.code)
        assertEquals(Stage.ARCHIVE, extraErr.stage)
        assertEquals("paths/extra.frag", extraErr.file)

        // PackageImporter end-to-end checks ensure invalid unvalidated shaders cannot bypass import
        for ((extraPath, folderName) in listOf(
            "scene.frag" to "s2_extra_scene",
            "paths/extra.frag" to "s2_extra_path",
        )) {
            val vtr = VtrFixtureBuilder.buildCustomZip(
                File(tempFolder.newFolder(folderName), "extra.vtr"),
                linkedMapOf(
                    "manifest.json" to manifestText.toByteArray(Charsets.UTF_8),
                    "paths/high.frag" to highFrag.toByteArray(Charsets.UTF_8),
                    "paths/lite.frag" to liteFrag.toByteArray(Charsets.UTF_8),
                    extraPath to "not valid glsl".toByteArray(Charsets.UTF_8),
                ),
            )
            var validatorCalled = false
            val paths = createTestPaths("${folderName}_store")
            val importer = PackageImporter(
                paths = paths,
                store = PackageStore(paths),
                shaderValidator = ShaderValidator { _, _, _ ->
                    validatorCalled = true
                    ShaderValidationOutcome.Valid(emptyList(), 2.0, false)
                },
            )
            val res = importer.importArchive(vtr)
            assertTrue("Expected E104 for $extraPath, got $res", res is ImportResult.Failed)
            val err = (res as ImportResult.Failed).error
            assertEquals("E104", err.code)
            assertEquals(Stage.ARCHIVE, err.stage)
            assertEquals(extraPath, err.file)
            assertFalse("ShaderValidator must not run when $extraPath fails manifest archive check", validatorCalled)
            assertTrue(paths.stagingRootDir.listFiles().orEmpty().isEmpty())
        }
    }

    @Test
    fun schema2ImporterAttributesGlValidationFailuresAndWarningsToFailingPath() {
        val vtr = buildSchema2SpikeZip(File(tempFolder.newFolder("s2_gl_attr"), "schema2-spike.vtr"))
        val highFrag = VtrFixtureBuilder.readFixtureResourceText("schema2_spike", "paths/high.frag")

        // A: 4-arg ShaderValidator fails on paths/high.frag
        run {
            val paths = createTestPaths("s2_gl_attr_high")
            val importer = PackageImporter(
                paths = paths,
                store = PackageStore(paths),
                shaderValidator = object : ShaderValidator {
                    override fun validate(manifest: Manifest, fragSource: String, stagingDir: File): ShaderValidationOutcome =
                        validate(manifest, fragSource, stagingDir, "scene.frag")

                    override fun validate(
                        manifest: Manifest,
                        fragSource: String,
                        stagingDir: File,
                        shaderFileName: String,
                    ): ShaderValidationOutcome = ShaderValidationOutcome.Invalid(
                        ImportError("E401", Stage.COMPILE, "compile error", file = shaderFileName),
                    )
                },
            )
            val res = importer.importArchive(vtr)
            assertTrue(res is ImportResult.Failed)
            assertEquals("E401", (res as ImportResult.Failed).error.code)
            assertEquals("paths/high.frag", res.error.file)
            assertFalse(paths.validatingSentinelFile.exists())
            assertTrue(paths.stagingRootDir.listFiles().orEmpty().isEmpty())
        }

        // B: 4-arg ShaderValidator passes high with W510 and fails on paths/lite.frag
        run {
            val paths = createTestPaths("s2_gl_attr_lite")
            val importer = PackageImporter(
                paths = paths,
                store = PackageStore(paths),
                shaderValidator = object : ShaderValidator {
                    override fun validate(manifest: Manifest, fragSource: String, stagingDir: File): ShaderValidationOutcome =
                        validate(manifest, fragSource, stagingDir, "scene.frag")

                    override fun validate(
                        manifest: Manifest,
                        fragSource: String,
                        stagingDir: File,
                        shaderFileName: String,
                    ): ShaderValidationOutcome = if (shaderFileName == "paths/high.frag") {
                        ShaderValidationOutcome.Valid(
                            listOf(ImportWarning("W510", Stage.REFLECT, "unused", file = shaderFileName)),
                            2.0,
                            false,
                        )
                    } else {
                        ShaderValidationOutcome.Invalid(
                            ImportError("E401", Stage.COMPILE, "compile error", file = shaderFileName),
                        )
                    }
                },
            )
            val res = importer.importArchive(vtr)
            assertTrue(res is ImportResult.Failed)
            assertEquals("E401", (res as ImportResult.Failed).error.code)
            assertEquals("paths/lite.frag", res.error.file)
            assertFalse(paths.validatingSentinelFile.exists())
            assertTrue(paths.stagingRootDir.listFiles().orEmpty().isEmpty())
        }

        // C: legacy 3-arg SAM lambda returning "scene.frag" has both errors and warnings rewritten to the active path
        run {
            val paths = createTestPaths("s2_gl_attr_legacy_err")
            val importer = PackageImporter(
                paths = paths,
                store = PackageStore(paths),
                shaderValidator = ShaderValidator { _, fragSource, _ ->
                    if (fragSource == highFrag) {
                        ShaderValidationOutcome.Valid(
                            listOf(ImportWarning("W510", Stage.REFLECT, "unused", file = "scene.frag")),
                            2.0,
                            false,
                        )
                    } else {
                        ShaderValidationOutcome.Invalid(
                            ImportError("E401", Stage.COMPILE, "compile error", file = "scene.frag"),
                        )
                    }
                },
            )
            val res = importer.importArchive(vtr)
            assertTrue(res is ImportResult.Failed)
            assertEquals("paths/lite.frag", (res as ImportResult.Failed).error.file)
            assertFalse(paths.validatingSentinelFile.exists())
            assertTrue(paths.stagingRootDir.listFiles().orEmpty().isEmpty())
        }

        run {
            val paths = createTestPaths("s2_gl_attr_legacy_warn")
            val importer = PackageImporter(
                paths = paths,
                store = PackageStore(paths),
                shaderValidator = ShaderValidator { _, _, _ ->
                    ShaderValidationOutcome.Valid(
                        listOf(ImportWarning("W510", Stage.REFLECT, "unused", file = "scene.frag")),
                        2.0,
                        false,
                    )
                },
            )
            val res = importer.importArchive(vtr)
            assertTrue(res is ImportResult.Installed)
            assertEquals(
                listOf("paths/high.frag", "paths/lite.frag"),
                (res as ImportResult.Installed).warnings.map { it.file },
            )
        }
    }

    @Test
    fun resolveSafeShaderFileRejectsTraversalAndNullBytes() {
        val pkgDir = tempFolder.newFolder("safe_shader_root")
        val pathsDir = File(pkgDir, "paths").apply { mkdirs() }
        File(pathsDir, "high.frag").writeText("// valid")

        assertNotNull(PackagePathAdapter.resolveSafeShaderFile(pkgDir, "paths/high.frag"))
        assertNull(PackagePathAdapter.resolveSafeShaderFile(pkgDir, "../evil.frag"))
        assertNull(PackagePathAdapter.resolveSafeShaderFile(pkgDir, "/abs/high.frag"))
        assertNull(PackagePathAdapter.resolveSafeShaderFile(pkgDir, "paths\\high.frag"))
        assertNull(PackagePathAdapter.resolveSafeShaderFile(pkgDir, "paths/high.frag\u0000.txt"))
        assertNull(PackagePathAdapter.resolveSafeShaderFile(pkgDir, "   "))
    }

    @Test
    fun untouchedLegacySamplesValidateAndAdaptToSingleDefaultPath() {
        for ((sampleName, relPath) in listOf(
            "event-horizon" to "samples/event-horizon/event-horizon.vtr",
            "aether-bloom" to "samples/aether-bloom/aether-bloom.vtr",
        )) {
            val vtr = locateRepoFile(relPath)
            assertNotNull("Expected $relPath to exist", vtr)
            val staging = tempFolder.newFolder("legacy_$sampleName")
            val extracted = VtrArchiveReader.extract(vtr!!, staging)
            assertTrue("Expected $sampleName extract success, got $extracted", extracted is ArchiveExtractResult.Success)
            val manifestRes = ManifestValidator.validate(
                File(staging, "manifest.json").readBytes(),
                (extracted as ArchiveExtractResult.Success).extractedFiles,
            )
            assertTrue("Expected $sampleName manifest valid, got $manifestRes", manifestRes is ManifestValidationResult.Valid)
            val manifest = (manifestRes as ManifestValidationResult.Valid).manifest
            assertEquals(1, manifest.schema)

            val adapted = PackagePathAdapter.fromDirectory(manifest, staging)
            assertNotNull("Expected $sampleName to adapt to MultiPathPackage", adapted)
            assertEquals(sampleName, adapted!!.id)
            assertEquals(setOf(RenderPathId.DEFAULT), adapted.paths.keys)
            val defaultPath = adapted.paths.getValue(RenderPathId.DEFAULT)
            assertEquals("scene.frag", defaultPath.shaderPath)
            assertEquals(QualityMode.TIER_LEGACY, defaultPath.qualityMode)
            assertTrue(defaultPath.fragSource.contains("#version 300 es"))
        }
    }

    private fun buildSchema2SpikeZip(outFile: File): File = VtrFixtureBuilder.buildCustomZip(
        outFile,
        linkedMapOf(
            "manifest.json" to VtrFixtureBuilder.readFixtureResourceText("schema2_spike", "manifest.json").toByteArray(Charsets.UTF_8),
            "paths/high.frag" to VtrFixtureBuilder.readFixtureResourceText("schema2_spike", "paths/high.frag").toByteArray(Charsets.UTF_8),
            "paths/lite.frag" to VtrFixtureBuilder.readFixtureResourceText("schema2_spike", "paths/lite.frag").toByteArray(Charsets.UTF_8),
        ),
    )

    private fun createTestPaths(name: String): VitroPaths {
        val root = tempFolder.newFolder(name)
        return VitroPaths(File(root, "files"), File(root, "cache"))
    }

    private fun locateRepoFile(relativePath: String): File? = listOf(
        File("../$relativePath"),
        File(relativePath),
    ).firstOrNull { it.isFile }

    private fun extractDeclaredUniforms(source: String): List<ReflectedUniform> {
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
