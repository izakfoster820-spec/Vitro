package com.izakfoster.vitro.pkg

import android.graphics.BitmapFactory
import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.izakfoster.vitro.core.AtomicFile
import com.izakfoster.vitro.core.VitroJson
import com.izakfoster.vitro.core.VitroPaths
import com.izakfoster.vitro.pkg.model.RenderPathId
import com.izakfoster.vitro.pkg.model.Stage
import com.izakfoster.vitro.pkg.model.ValidatorSentinel
import kotlinx.serialization.encodeToString
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Instrumented Strike 2 verification gate running the full `.vtr` importer & [GlValidator]
 * against real OpenGL ES 3.0 (SwiftShader on CI / hardware GPU on devices).
 */
@RunWith(AndroidJUnit4::class)
class PackageImportInstrumentedTest {

    private lateinit var sandboxRoot: File
    private lateinit var paths: VitroPaths
    private lateinit var store: PackageStore
    private lateinit var importer: PackageImporter

    @Before
    fun setUp() {
        val targetContext = InstrumentationRegistry.getInstrumentation().targetContext
        sandboxRoot = File(targetContext.cacheDir, "s2_test_${UUID.randomUUID()}").apply { mkdirs() }
        paths = VitroPaths(
            filesDir = File(sandboxRoot, "files").apply { mkdirs() },
            cacheDir = File(sandboxRoot, "cache").apply { mkdirs() },
        )
        store = PackageStore(paths)
        importer = PackageImporter(
            paths = paths,
            store = store,
            shaderValidator = GlValidator(),
        )
    }

    @After
    fun tearDown() {
        sandboxRoot.deleteRecursively()
    }

    @Test
    fun validFullInstallsAndSecondImportAsksToReplaceAndSwapsAtomically() {
        val v1Vtr = packAssetFixture(
            fixtureName = "valid_full",
            extraEntries = mapOf(
                "textures/plasma.png" to createSolidPng(32, 32, 240, 150, 70, 255),
                "textures/noise.png" to createSolidPng(32, 32, 128, 128, 128, 0),
            ),
        )

        val first = importer.importArchive(v1Vtr)
        assertTrue("Expected valid_full to install, got $first", first is ImportResult.Installed)
        val installedV1 = (first as ImportResult.Installed).installedPackage
        assertEquals("valid-full", installedV1.id)
        assertEquals("1.0.0", installedV1.manifest.version)
        assertFalse(first.replaced)
        assertTrue(
            "Expected no W510 reflection warnings for valid_full, got ${first.warnings}",
            first.warnings.none { it.code == "W510" },
        )

        // Verify auto-generated preview.webp dimensions (360x640)
        val previewFile = installedV1.previewFile
        assertNotNull("Auto-generated preview.webp must exist", previewFile)
        val previewBitmap = BitmapFactory.decodeFile(previewFile!!.absolutePath)
        assertNotNull(previewBitmap)
        try {
            assertEquals(GlValidator.TRIAL_WIDTH, previewBitmap.width)
            assertEquals(GlValidator.TRIAL_HEIGHT, previewBitmap.height)
        } finally {
            previewBitmap.recycle()
        }

        // Verify installed directory contents
        assertTrue(File(installedV1.directory, "manifest.json").isFile)
        assertTrue(File(installedV1.directory, "scene.frag").isFile)
        assertTrue(File(installedV1.directory, "textures/plasma.png").isFile)
        assertTrue(File(installedV1.directory, "textures/noise.png").isFile)
        assertFalse(paths.validatingSentinelFile.exists())
        assertTrue(paths.stagingRootDir.listFiles().orEmpty().isEmpty())
        assertTrue(paths.trashRootDir.listFiles().orEmpty().isEmpty())

        // Second import with same id ("valid-full") and updated version "2.0.0"
        val v2Manifest = readAssetText("vtr/valid_full/manifest.json")
            .replace(""""version": "1.0.0"""", """"version": "2.0.0"""")
        val v2Frag = readAssetText("vtr/valid_full/scene.frag")
        val v2Vtr = writeZip(
            File(sandboxRoot, "valid_full_v2.vtr"),
            mapOf(
                "manifest.json" to v2Manifest.toByteArray(Charsets.UTF_8),
                "scene.frag" to v2Frag.toByteArray(Charsets.UTF_8),
                "textures/plasma.png" to createSolidPng(32, 32, 80, 180, 250, 255),
                "textures/noise.png" to createSolidPng(32, 32, 90, 90, 90, 0),
            ),
        )

        val second = importer.importArchive(v2Vtr)
        assertTrue("Expected NeedsReplaceConfirmation, got $second", second is ImportResult.NeedsReplaceConfirmation)
        val confirmation = second as ImportResult.NeedsReplaceConfirmation
        assertEquals("1.0.0", confirmation.existing.manifest.version)
        assertEquals("2.0.0", confirmation.incoming.version)

        // Confirm replace -> atomic swap & trash deleted
        val swapped = confirmation.pendingInstall.confirmReplace()
        assertTrue("Expected Installed(replaced=true), got $swapped", swapped is ImportResult.Installed)
        val installedV2 = (swapped as ImportResult.Installed).installedPackage
        assertTrue(swapped.replaced)
        assertEquals("2.0.0", installedV2.manifest.version)
        assertEquals("2.0.0", store.getInstalled("valid-full")?.manifest?.version)
        assertTrue(File(installedV2.directory, "preview.webp").isFile)
        assertTrue(paths.stagingRootDir.listFiles().orEmpty().isEmpty())
        assertTrue(paths.trashRootDir.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun compileErrorLine12ReportsExactLineAndSourceExcerpt() {
        val vtr = packAssetFixture("compile_error_line_12")
        val result = importer.importArchive(vtr)

        assertTrue("Expected compile error, got $result", result is ImportResult.Failed)
        val err = (result as ImportResult.Failed).error
        assertEquals("E401", err.code)
        assertEquals(Stage.COMPILE, err.stage)
        assertEquals("scene.frag", err.file)
        assertEquals("Expected exact error line 12 (rawLog=${err.rawLog})", 12, err.line)
        assertNotNull("Expected non-null raw compiler log", err.rawLog)
        assertTrue("Expected non-blank raw compiler log", err.rawLog!!.isNotBlank())
        assertNotNull("Expected source excerpt around line 12", err.excerpt)
        assertTrue(
            "Excerpt must contain line 12 source",
            err.excerpt!!.any { (lineNo, text) -> lineNo == 12 && text.contains("undeclaredIdentifier") },
        )
        assertTrue(paths.stagingRootDir.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun glReflectionCatchesUndeclaredTypeMismatchFragColorAndUnusedParamWarning() {
        // undeclared_uniform -> E502
        val undeclared = importer.importArchive(packAssetFixture("undeclared_uniform"))
        assertTrue("Expected E502, got $undeclared", undeclared is ImportResult.Failed)
        assertEquals("E502", (undeclared as ImportResult.Failed).error.code)
        assertEquals(Stage.REFLECT, undeclared.error.stage)

        // type_mismatch_color_as_float -> E503
        val mismatch = importer.importArchive(packAssetFixture("type_mismatch_color_as_float"))
        assertTrue("Expected E503, got $mismatch", mismatch is ImportResult.Failed)
        assertEquals("E503", (mismatch as ImportResult.Failed).error.code)
        assertEquals(Stage.REFLECT, mismatch.error.stage)

        // wrong_frag_out (otherColor instead of fragColor) -> E504
        val wrongName = importer.importArchive(packAssetFixture("wrong_frag_out"))
        assertTrue("Expected E504 for wrong output name, got $wrongName", wrongName is ImportResult.Failed)
        assertEquals("E504", (wrongName as ImportResult.Failed).error.code)
        assertTrue(
            "Expected SOURCE or REFLECT stage for E504, got ${wrongName.error.stage}",
            wrongName.error.stage == Stage.REFLECT || wrongName.error.stage == Stage.SOURCE,
        )

        // wrong_frag_loc (layout(location = 1) out vec4 fragColor) -> E504
        val wrongLoc = importer.importArchive(packAssetFixture("wrong_frag_loc"))
        assertTrue("Expected E504 for location != 0, got $wrongLoc", wrongLoc is ImportResult.Failed)
        assertEquals("E504", (wrongLoc as ImportResult.Failed).error.code)
        assertTrue(
            "Expected SOURCE or REFLECT stage for E504, got ${wrongLoc.error.stage}",
            wrongLoc.error.stage == Stage.REFLECT || wrongLoc.error.stage == Stage.SOURCE,
        )

        // unused_param -> installs cleanly with W510 warning
        val unused = importer.importArchive(packAssetFixture("unused_param"))
        assertTrue("Expected unused_param to install with W510, got $unused", unused is ImportResult.Installed)
        val warnings = (unused as ImportResult.Installed).warnings
        assertTrue("Expected W510 warning, got $warnings", warnings.any { it.code == "W510" })
    }

    @Test
    fun missingPreviewGeneratesRightSideUp360x640CompositeWebp() {
        // gradient_preview emits linear red on top (vUv.y > 0.5) and linear blue on bottom (vUv.y <= 0.5)
        val vtr = packAssetFixture("gradient_preview")
        val result = importer.importArchive(vtr)

        assertTrue("Expected gradient_preview to install, got $result", result is ImportResult.Installed)
        val previewFile = (result as ImportResult.Installed).installedPackage.previewFile
        assertNotNull("Expected auto-generated preview.webp", previewFile)

        val bitmap = BitmapFactory.decodeFile(previewFile!!.absolutePath)
        assertNotNull("Generated preview.webp must decode cleanly", bitmap)
        try {
            assertEquals(360, bitmap.width)
            assertEquals(640, bitmap.height)

            // Bitmap y=40 is near TOP (should be red); y=600 is near BOTTOM (should be blue).
            val topPx = bitmap.getPixel(180, 40)
            val topR = Color.red(topPx)
            val topG = Color.green(topPx)
            val topB = Color.blue(topPx)
            assertTrue(
                "Top of preview.webp must be red (proves vertical flip + RGB order), got ($topR,$topG,$topB)",
                topR > 180 && topR > topB + 120 && topR > topG + 120,
            )

            val bottomPx = bitmap.getPixel(180, 600)
            val botR = Color.red(bottomPx)
            val botG = Color.green(bottomPx)
            val botB = Color.blue(bottomPx)
            assertTrue(
                "Bottom of preview.webp must be blue (proves vertical flip + RGB order), got ($botR,$botG,$botB)",
                botB > 180 && botB > botR + 120 && botB > botG + 120,
            )
        } finally {
            bitmap.recycle()
        }
    }

    @Test
    fun injectedLowTrialBudgetTriggersE712Deterministically() {
        val strictImporter = PackageImporter(
            paths = paths,
            store = store,
            shaderValidator = GlValidator(
                trialBudget = TrialBudget(
                    maxSingleFrameMs = 0.001,
                    autoRelaxForSoftwareRenderer = false,
                ),
            ),
        )
        val vtr = packAssetFixture("valid_min")
        val result = strictImporter.importArchive(vtr)

        assertTrue("Expected E712 with 0.001 ms ceiling, got $result", result is ImportResult.Failed)
        val err = (result as ImportResult.Failed).error
        assertEquals("E712", err.code)
        assertEquals(Stage.TRIAL, err.stage)
        assertTrue(paths.stagingRootDir.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun textureDimensionBombAndOverBudgetAreRejectedWithoutOom() {
        val bombResult = importer.importArchive(packAssetFixture("png_dimension_bomb"))
        assertTrue("Expected E601, got $bombResult", bombResult is ImportResult.Failed)
        assertEquals("E601", (bombResult as ImportResult.Failed).error.code)
        assertEquals(Stage.TEXTURE, bombResult.error.stage)

        val png2048 = createSolidPng(2048, 2048, 60, 120, 180, 255)
        val overBudgetVtr = packAssetFixture(
            fixtureName = "texture_over_budget",
            extraEntries = mapOf(
                "textures/tex_a.png" to png2048,
                "textures/tex_b.png" to png2048,
                "textures/tex_c.png" to png2048,
                "textures/tex_d.png" to png2048,
                "textures/tex_e.png" to png2048,
            ),
        )
        val budgetResult = importer.importArchive(overBudgetVtr)
        assertTrue("Expected E602, got $budgetResult", budgetResult is ImportResult.Failed)
        assertEquals("E602", (budgetResult as ImportResult.Failed).error.code)
        assertEquals(Stage.TEXTURE, budgetResult.error.stage)
    }

    @Test
    fun forcedMidPipelineExceptionLeavesNoStagingTrashOrSentinel() {
        val throwingImporter = PackageImporter(
            paths = paths,
            store = store,
            shaderValidator = ShaderValidator { _, _, _ ->
                throw RuntimeException("Simulated mid-pipeline exception")
            },
        )
        val vtr = packAssetFixture("valid_min")
        val result = throwingImporter.importStream(vtr.inputStream())

        assertTrue(result is ImportResult.Failed)
        assertFalse(paths.validatingSentinelFile.exists())
        assertTrue(paths.stagingRootDir.listFiles().orEmpty().isEmpty())
        assertTrue(paths.trashRootDir.listFiles().orEmpty().isEmpty())
        assertTrue(paths.importCacheDir.listFiles().orEmpty().isEmpty())
        assertTrue(store.listInstalled().isEmpty())
    }

    @Test
    fun validatorSentinelQuarantinesHashAsE701AfterStartupCleanup() {
        val vtr = packAssetFixture("valid_min")
        val hash = PackageImporter.sha256Hex(vtr)

        AtomicFile.writeText(
            paths.validatingSentinelFile,
            VitroJson.strict.encodeToString(ValidatorSentinel(id = "valid-min", sha256 = hash)),
        )

        val cleanup = store.startupCleanup(isMainProcess = true)
        assertFalse(cleanup.skipped)
        assertEquals(hash, cleanup.crashedSentinel?.sha256)
        assertTrue(store.isCrashQuarantined(hash))

        val reimport = importer.importArchive(vtr)
        assertTrue("Expected E701 for crashed hash, got $reimport", reimport is ImportResult.Failed)
        assertEquals("E701", (reimport as ImportResult.Failed).error.code)
        assertEquals(Stage.TRIAL, reimport.error.stage)
    }

    @Test
    fun helloVitroSampleInstallsCleanlyWithZeroWarnings() {
        val vtr = packAssetFixture("hello_vitro")
        val result = importer.importArchive(vtr)
        assertTrue("Expected hello-vitro to install cleanly, got $result", result is ImportResult.Installed)
        val installed = result as ImportResult.Installed
        assertEquals("hello-vitro", installed.installedPackage.id)
        assertTrue(
            "Expected zero W510 reflection warnings for hello-vitro, got ${installed.warnings}",
            installed.warnings.none { it.code == "W510" },
        )
        assertNotNull(installed.installedPackage.previewFile)
    }

    @Test
    fun schema2ValidatesBothHighAndLiteThroughRealGlValidator() {
        val highFrag = """
            #version 300 es
            precision highp float;
            in vec2 vUv;
            out vec4 fragColor;
            uniform vec3 pAccent;
            void main() {
                fragColor = vec4(pAccent * (0.4 + 0.6 * vUv.x), 1.0);
            }
        """.trimIndent() + "\n"
        val validLiteFrag = """
            #version 300 es
            precision mediump float;
            in vec2 vUv;
            out vec4 fragColor;
            void main() {
                fragColor = vec4(vUv.x, vUv.y, 0.5, 1.0);
            }
        """.trimIndent() + "\n"
        val compileErrorLiteFrag = """
            #version 300 es
            precision mediump float;
            out vec4 fragColor;
            void main() {
                thisIsNotValidGlsl();
                fragColor = vec4(1.0);
            }
        """.trimIndent() + "\n"
        val undeclaredUniformLiteFrag = """
            #version 300 es
            precision mediump float;
            out vec4 fragColor;
            uniform float pUndeclared;
            void main() {
                fragColor = vec4(pUndeclared, 0.0, 0.0, 1.0);
            }
        """.trimIndent() + "\n"

        fun manifestJson(id: String): String = """
            {
              "schema": 2,
              "id": "$id",
              "name": "S2 GL Test",
              "version": "1.0.0",
              "params": [
                {
                  "id": "pAccent",
                  "type": "color",
                  "label": "Accent",
                  "default": "#7CF6FF"
                }
              ],
              "paths": {
                "high": { "shader": "paths/high.frag" },
                "lite": { "shader": "paths/lite.frag" }
              }
            }
        """.trimIndent()

        // 1. Valid Schema 2 package: high uses pAccent; lite omits pAccent so W510 must point to paths/lite.frag.
        val validVtr = writeZip(
            File(sandboxRoot, "s2_valid_gl.vtr"),
            linkedMapOf(
                "manifest.json" to manifestJson("s2-valid-gl").toByteArray(Charsets.UTF_8),
                "paths/high.frag" to highFrag.toByteArray(Charsets.UTF_8),
                "paths/lite.frag" to validLiteFrag.toByteArray(Charsets.UTF_8),
            ),
        )
        val validRes = importer.importArchive(validVtr)
        assertTrue("Expected valid schema 2 install, got $validRes", validRes is ImportResult.Installed)
        val installed = (validRes as ImportResult.Installed).installedPackage
        val w510 = validRes.warnings.filter { it.code == "W510" }
        assertEquals("Expected W510 only on paths/lite.frag, got $w510", listOf("paths/lite.frag"), w510.map { it.file })
        assertTrue("Expected W510 message to name paths/lite.frag, got ${w510.first().message}", w510.first().message.contains("paths/lite.frag"))

        val previewFile = installed.previewFile
        assertNotNull("Auto-generated preview.webp must exist for schema 2", previewFile)
        val previewBitmap = BitmapFactory.decodeFile(previewFile!!.absolutePath)
        assertNotNull(previewBitmap)
        try {
            assertEquals(GlValidator.TRIAL_WIDTH, previewBitmap.width)
            assertEquals(GlValidator.TRIAL_HEIGHT, previewBitmap.height)
        } finally {
            previewBitmap.recycle()
        }
        val multi = store.loadMultiPathPackage("s2-valid-gl")
        assertNotNull(multi)
        assertEquals(setOf(RenderPathId.HIGH, RenderPathId.LITE), multi!!.paths.keys)
        assertFalse(paths.validatingSentinelFile.exists())
        assertTrue(paths.stagingRootDir.listFiles().orEmpty().isEmpty())

        // 2. Compile error in paths/lite.frag must fail with E401 attributed to paths/lite.frag.
        val compileErrVtr = writeZip(
            File(sandboxRoot, "s2_compile_err.vtr"),
            linkedMapOf(
                "manifest.json" to manifestJson("s2-compile-err").toByteArray(Charsets.UTF_8),
                "paths/high.frag" to highFrag.toByteArray(Charsets.UTF_8),
                "paths/lite.frag" to compileErrorLiteFrag.toByteArray(Charsets.UTF_8),
            ),
        )
        val compileRes = importer.importArchive(compileErrVtr)
        assertTrue("Expected E401 for broken lite shader, got $compileRes", compileRes is ImportResult.Failed)
        val compileErr = (compileRes as ImportResult.Failed).error
        assertEquals("E401", compileErr.code)
        assertEquals(Stage.COMPILE, compileErr.stage)
        assertEquals("paths/lite.frag", compileErr.file)
        assertFalse(paths.validatingSentinelFile.exists())
        assertTrue(paths.stagingRootDir.listFiles().orEmpty().isEmpty())

        // 3. Undeclared uniform in paths/lite.frag must fail with E502 attributed to paths/lite.frag.
        val reflectErrVtr = writeZip(
            File(sandboxRoot, "s2_reflect_err.vtr"),
            linkedMapOf(
                "manifest.json" to manifestJson("s2-reflect-err").toByteArray(Charsets.UTF_8),
                "paths/high.frag" to highFrag.toByteArray(Charsets.UTF_8),
                "paths/lite.frag" to undeclaredUniformLiteFrag.toByteArray(Charsets.UTF_8),
            ),
        )
        val reflectRes = importer.importArchive(reflectErrVtr)
        assertTrue("Expected E502 for undeclared uniform in lite shader, got $reflectRes", reflectRes is ImportResult.Failed)
        val reflectErr = (reflectRes as ImportResult.Failed).error
        assertEquals("E502", reflectErr.code)
        assertEquals(Stage.REFLECT, reflectErr.stage)
        assertEquals("paths/lite.frag", reflectErr.file)
        assertFalse(paths.validatingSentinelFile.exists())
        assertTrue(paths.stagingRootDir.listFiles().orEmpty().isEmpty())
    }

    private fun packAssetFixture(
        fixtureName: String,
        extraEntries: Map<String, ByteArray> = emptyMap(),
    ): File {
        val entries = LinkedHashMap<String, ByteArray>()
        collectAssetEntries("vtr/$fixtureName", "", entries)
        entries.putAll(extraEntries)
        return writeZip(File(sandboxRoot, "${fixtureName}_${UUID.randomUUID()}.vtr"), entries)
    }

    private fun collectAssetEntries(
        assetPath: String,
        relPrefix: String,
        out: MutableMap<String, ByteArray>,
    ) {
        val assets = InstrumentationRegistry.getInstrumentation().context.assets
        val children = assets.list(assetPath).orEmpty().sorted()
        if (children.isEmpty()) {
            val bytes = assets.open(assetPath).use { it.readBytes() }
            out[relPrefix] = bytes
            return
        }
        for (child in children) {
            val childAsset = "$assetPath/$child"
            val childRel = if (relPrefix.isEmpty()) child else "$relPrefix/$child"
            collectAssetEntries(childAsset, childRel, out)
        }
    }

    private fun readAssetText(assetPath: String): String {
        val assets = InstrumentationRegistry.getInstrumentation().context.assets
        return assets.open(assetPath).use { it.readBytes().toString(Charsets.UTF_8) }
    }

    private fun writeZip(outFile: File, entries: Map<String, ByteArray>): File {
        outFile.parentFile?.mkdirs()
        ZipOutputStream(FileOutputStream(outFile)).use { zos ->
            for ((name, data) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(data)
                zos.closeEntry()
            }
        }
        return outFile
    }

    private fun createSolidPng(width: Int, height: Int, r: Int, g: Int, b: Int, a: Int): ByteArray {
        val raw = ByteArray(height * (1 + width * 4))
        var pos = 0
        for (y in 0 until height) {
            raw[pos++] = 0
            for (x in 0 until width) {
                raw[pos++] = r.toByte()
                raw[pos++] = g.toByte()
                raw[pos++] = b.toByte()
                raw[pos++] = a.toByte()
            }
        }
        val deflater = Deflater(Deflater.BEST_SPEED).apply {
            setInput(raw)
            finish()
        }
        val compressedOut = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (!deflater.finished()) {
            val n = deflater.deflate(buf)
            compressedOut.write(buf, 0, n)
        }
        deflater.end()

        val baos = ByteArrayOutputStream()
        val out = DataOutputStream(baos)
        out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        val ihdr = ByteArrayOutputStream().apply {
            DataOutputStream(this).apply {
                writeInt(width)
                writeInt(height)
                writeByte(8)
                writeByte(6)
                writeByte(0)
                writeByte(0)
                writeByte(0)
            }
        }.toByteArray()
        writePngChunk(out, "IHDR", ihdr)
        writePngChunk(out, "IDAT", compressedOut.toByteArray())
        writePngChunk(out, "IEND", ByteArray(0))
        out.flush()
        return baos.toByteArray()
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
}
