package com.izakfoster.vitro.pkg

import com.izakfoster.vitro.core.AtomicFile
import com.izakfoster.vitro.core.Clock
import com.izakfoster.vitro.core.VitroJson
import com.izakfoster.vitro.core.VitroPaths
import com.izakfoster.vitro.pkg.model.Stage
import com.izakfoster.vitro.pkg.model.ValidatorSentinel
import kotlinx.serialization.encodeToString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File

class PackageStoreAndImporterTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class FakeClock(var nowMs: Long = 1_700_000_000_000L) : Clock {
        override fun monotonicNanos(): Long = nowMs * 1_000_000L
        override fun currentTimeMillis(): Long = nowMs
    }

    private fun newPaths(): VitroPaths = VitroPaths(
        filesDir = tempFolder.newFolder("files_${System.nanoTime()}"),
        cacheDir = tempFolder.newFolder("cache_${System.nanoTime()}"),
    )

    private val passThroughValidator = ShaderValidator { _, _, _ ->
        ShaderValidationOutcome.Valid(
            warnings = emptyList(),
            medianFrameMs = 4.0,
            generatedPreview = false,
        )
    }

    @Test
    fun startupCleanupRunsOnlyInMainProcessAndQuarantinesCrashedSentinelE701() {
        val paths = newPaths()
        val store = PackageStore(paths, FakeClock())

        // Create leftover staging/trash/import files + validating.json crash sentinel
        val staleStaging = File(paths.stagingRootDir, "abandoned-uuid").apply {
            mkdirs()
            File(this, "scene.frag").writeText("leftover")
        }
        val staleTrash = File(paths.trashRootDir, "old-pkg-123").apply {
            mkdirs()
            File(this, "manifest.json").writeText("{}")
        }
        val staleCache = File(paths.importCacheDir, "tmp.vtr").apply {
            parentFile?.mkdirs()
            writeBytes(byteArrayOf(1, 2, 3))
        }

        val vtrFile = VtrFixtureBuilder.buildFixture("valid_min", File(tempFolder.newFolder("src_e701"), "crasher.vtr"))
        val vtrHash = PackageImporter.sha256Hex(vtrFile)

        AtomicFile.writeText(
            paths.validatingSentinelFile,
            VitroJson.strict.encodeToString(ValidatorSentinel(id = "valid-min", sha256 = vtrHash)),
        )

        // Calling startupCleanup from :wallpaper (isMainProcess = false) MUST be a strict no-op
        val skipped = store.startupCleanup(isMainProcess = false)
        assertTrue(skipped.skipped)
        assertTrue(staleStaging.exists())
        assertTrue(staleTrash.exists())
        assertTrue(staleCache.exists())
        assertTrue(paths.validatingSentinelFile.exists())

        // Calling startupCleanup from UI process (isMainProcess = true) cleans everything & flags hash
        val ran = store.startupCleanup(isMainProcess = true)
        assertFalse(ran.skipped)
        assertEquals(vtrHash, ran.crashedSentinel?.sha256)
        assertFalse(staleStaging.exists())
        assertFalse(staleTrash.exists())
        assertFalse(staleCache.exists())
        assertFalse(paths.validatingSentinelFile.exists())
        assertTrue(store.isCrashQuarantined(vtrHash))

        // Re-importing the crashed archive MUST fail immediately with E701 without calling ShaderValidator
        var validatorCalled = false
        val importer = PackageImporter(
            paths = paths,
            store = store,
            shaderValidator = ShaderValidator { _, _, _ ->
                validatorCalled = true
                ShaderValidationOutcome.Valid(emptyList(), 1.0, false)
            },
        )
        val result = importer.importArchive(vtrFile)
        assertFalse("Quarantined hash must never reach GlValidator", validatorCalled)
        assertTrue(result is ImportResult.Failed)
        val err = (result as ImportResult.Failed).error
        assertEquals("E701", err.code)
        assertEquals(Stage.TRIAL, err.stage)
    }

    @Test
    fun installReplaceCancelDeleteAndExportRoundTripWorkAtomically() {
        val paths = newPaths()
        val clock = FakeClock()
        val store = PackageStore(paths, clock)

        var sentinelPresentDuringValidation = false
        val importer = PackageImporter(
            paths = paths,
            store = store,
            shaderValidator = ShaderValidator { _, _, _ ->
                sentinelPresentDuringValidation = paths.validatingSentinelFile.exists()
                ShaderValidationOutcome.Valid(emptyList(), 3.0, false)
            },
        )

        val v1Archive = VtrFixtureBuilder.buildFixture("valid_full", File(tempFolder.newFolder("imp_v1"), "full_v1.vtr"))
        val res1 = importer.importArchive(v1Archive)
        assertTrue(sentinelPresentDuringValidation)
        assertFalse("validating.json must be cleared after validation", paths.validatingSentinelFile.exists())
        assertTrue("Expected Installed, got $res1", res1 is ImportResult.Installed)
        val installedV1 = (res1 as ImportResult.Installed).installedPackage
        assertEquals("valid-full", installedV1.id)
        assertEquals("1.0.0", installedV1.manifest.version)
        assertFalse(res1.replaced)

        // Verify loadPackage bridges to Strike 1 LoadedPackage
        val loaded = store.loadPackage("valid-full")
        assertNotNull(loaded)
        assertEquals(2, loaded!!.textures.size)
        assertTrue(File(loaded.textures[0].absolutePath).isFile)

        // Build v2 with same id "valid-full" and version "2.0.0"
        val v2Manifest = VtrFixtureBuilder.readFixtureResourceText("valid_full", "manifest.json")
            .replace(""""version": "1.0.0"""", """"version": "2.0.0"""")
        val v2Frag = VtrFixtureBuilder.readFixtureResourceText("valid_full", "scene.frag")
        val v2Archive = VtrFixtureBuilder.buildCustomZip(
            File(tempFolder.newFolder("imp_v2"), "full_v2.vtr"),
            mapOf(
                "manifest.json" to v2Manifest.toByteArray(),
                "scene.frag" to v2Frag.toByteArray(),
                "textures/plasma.png" to VtrFixtureBuilder.createSolidPng(16, 16, 10, 20, 30, 255),
                "textures/noise.png" to VtrFixtureBuilder.createSolidPng(16, 16, 40, 50, 60, 255),
            ),
        )

        // Second import with same id must ask to replace
        val res2 = importer.importArchive(v2Archive)
        assertTrue("Expected NeedsReplaceConfirmation, got $res2", res2 is ImportResult.NeedsReplaceConfirmation)
        val confirm = res2 as ImportResult.NeedsReplaceConfirmation
        assertEquals("1.0.0", confirm.existing.manifest.version)
        assertEquals("2.0.0", confirm.incoming.version)

        // Confirm replace swaps atomically
        clock.nowMs += 1000L
        val replaced = confirm.pendingInstall.confirmReplace()
        assertTrue("Expected Installed(replaced=true), got $replaced", replaced is ImportResult.Installed)
        val installedV2 = (replaced as ImportResult.Installed).installedPackage
        assertTrue(replaced.replaced)
        assertEquals("2.0.0", installedV2.manifest.version)
        assertEquals("2.0.0", store.getInstalled("valid-full")?.manifest?.version)
        assertTrue(paths.stagingRootDir.listFiles().orEmpty().isEmpty())
        assertTrue(paths.trashRootDir.listFiles().orEmpty().isEmpty())

        // Cancel flow deletes staging and keeps v2 intact
        val res3 = importer.importArchive(v1Archive) as ImportResult.NeedsReplaceConfirmation
        res3.pendingInstall.cancel()
        assertEquals("2.0.0", store.getInstalled("valid-full")?.manifest?.version)
        assertTrue(paths.stagingRootDir.listFiles().orEmpty().isEmpty())

        // Export package -> delete -> re-import exported .vtr succeeds cleanly
        val exportedBytes = ByteArrayOutputStream()
        assertTrue(store.exportPackage("valid-full", exportedBytes))
        assertTrue(store.deletePackage("valid-full"))
        assertNull(store.getInstalled("valid-full"))

        val reimported = importer.importStream(ByteArrayInputStream(exportedBytes.toByteArray()))
        assertTrue("Re-import of exported .vtr must succeed: $reimported", reimported is ImportResult.Installed)
        assertEquals("2.0.0", store.getInstalled("valid-full")?.manifest?.version)
    }

    @Test
    fun forcedMidPipelineExceptionLeavesNoStagingTrashCacheOrSentinelBehind() {
        val paths = newPaths()
        val store = PackageStore(paths, FakeClock())
        val throwingImporter = PackageImporter(
            paths = paths,
            store = store,
            shaderValidator = ShaderValidator { _, _, _ ->
                throw IllegalStateException("Forced mid-pipeline failure")
            },
        )

        val archive = VtrFixtureBuilder.buildFixture("valid_min", File(tempFolder.newFolder("boom"), "min.vtr"))
        val res = throwingImporter.importStream(archive.inputStream())
        assertTrue(res is ImportResult.Failed)
        assertFalse(paths.validatingSentinelFile.exists())
        assertTrue(paths.stagingRootDir.listFiles().orEmpty().isEmpty())
        assertTrue(paths.trashRootDir.listFiles().orEmpty().isEmpty())
        assertTrue(paths.importCacheDir.listFiles().orEmpty().isEmpty())
        assertTrue(store.listInstalled().isEmpty())
    }

    @Test
    fun importStreamEnforcesArchiveSizeCapE101() {
        val paths = newPaths()
        val store = PackageStore(paths, FakeClock())
        val importer = PackageImporter(
            paths = paths,
            store = store,
            shaderValidator = passThroughValidator,
            archiveLimits = ArchiveLimits(maxArchiveBytes = 128L),
        )
        val res = importer.importStream(ByteArrayInputStream(ByteArray(256) { 0x50 }))
        assertTrue(res is ImportResult.Failed)
        assertEquals("E101", (res as ImportResult.Failed).error.code)
        assertTrue(paths.importCacheDir.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun trialBudgetRelaxesCeilingOnSoftwareRendererOnlyWhenEnabled() {
        val defaultBudget = TrialBudget()
        assertEquals(1000.0, defaultBudget.effectiveMaxSingleFrameMs(isSoftwareRenderer = false), 1e-6)
        assertEquals(5000.0, defaultBudget.effectiveMaxSingleFrameMs(isSoftwareRenderer = true), 1e-6)
        assertEquals(100.0, defaultBudget.effectiveWarnMedianMs(isSoftwareRenderer = false), 1e-6)
        assertEquals(500.0, defaultBudget.effectiveWarnMedianMs(isSoftwareRenderer = true), 1e-6)

        val strictInjected = TrialBudget(maxSingleFrameMs = 0.01, autoRelaxForSoftwareRenderer = false)
        assertEquals(0.01, strictInjected.effectiveMaxSingleFrameMs(isSoftwareRenderer = true), 1e-6)
    }

    @Test
    fun helloVitroReferenceSamplePassesAllPureValidationStagesWithZeroWarnings() {
        // Locate repo-root samples/hello-vitro/ (works whether Gradle CWD is root or :app)
        val sampleDir = listOf(File("../samples/hello-vitro"), File("samples/hello-vitro"))
            .firstOrNull { it.isDirectory }
        assertNotNull("Expected samples/hello-vitro/ reference package directory to exist", sampleDir)

        val manifestFile = File(sampleDir!!, "manifest.json")
        val fragFile = File(sampleDir, "scene.frag")
        assertTrue(manifestFile.isFile)
        assertTrue(fragFile.isFile)

        val vtrFile = VtrFixtureBuilder.buildCustomZip(
            File(tempFolder.newFolder("hello_vitro"), "hello-vitro.vtr"),
            mapOf(
                "manifest.json" to manifestFile.readBytes(),
                "scene.frag" to fragFile.readBytes(),
            ),
        )
        val staging = tempFolder.newFolder("hello_vitro_staging")
        val extracted = VtrArchiveReader.extract(vtrFile, staging) as ArchiveExtractResult.Success
        val manifest = (ManifestValidator.validate(
            File(staging, "manifest.json").readBytes(),
            availableFiles = extracted.extractedFiles,
        ) as ManifestValidationResult.Valid).manifest
        val source = (ShaderSourceRules.validate(File(staging, "scene.frag").readBytes())
            as SourceValidationResult.Valid).source

        val uniformRegex = Regex("""\buniform\s+(?:highp|mediump|lowp\s+)?(float|vec2|vec3|vec4|int|bool|sampler2D)\s+([A-Za-z_][A-Za-z0-9_]*)\s*;""")
        val reflected = uniformRegex.findAll(ShaderSourceRules.stripCommentsPreservingLines(source)).map { m ->
            val glType = when (m.groupValues[1]) {
                "float" -> GlTypes.GL_FLOAT
                "vec2" -> GlTypes.GL_FLOAT_VEC2
                "vec3" -> GlTypes.GL_FLOAT_VEC3
                "vec4" -> GlTypes.GL_FLOAT_VEC4
                "int" -> GlTypes.GL_INT
                "bool" -> GlTypes.GL_BOOL
                "sampler2D" -> GlTypes.GL_SAMPLER_2D
                else -> 0
            }
            ReflectedUniform(m.groupValues[2], glType)
        }.toList()

        val reflectRes = UniformReflectionValidator.validate(manifest, reflected)
        assertTrue("Expected hello-vitro reflection to pass, got $reflectRes", reflectRes is ReflectionValidationResult.Valid)
        assertTrue(
            "Expected hello-vitro to have zero warnings, got ${(reflectRes as ReflectionValidationResult.Valid).warnings}",
            reflectRes.warnings.isEmpty(),
        )
    }
}
