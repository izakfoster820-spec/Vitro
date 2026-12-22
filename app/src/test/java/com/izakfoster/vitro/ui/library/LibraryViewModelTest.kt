package com.izakfoster.vitro.ui.library

import com.izakfoster.vitro.core.VitroPaths
import com.izakfoster.vitro.data.ActiveConfig
import com.izakfoster.vitro.data.ActiveConfigStore
import com.izakfoster.vitro.data.PresetStore
import com.izakfoster.vitro.data.WallpaperState
import com.izakfoster.vitro.data.WallpaperStatus
import com.izakfoster.vitro.data.WallpaperStatusStore
import com.izakfoster.vitro.pkg.PackageImporter
import com.izakfoster.vitro.pkg.PackageStore
import com.izakfoster.vitro.pkg.ShaderValidationOutcome
import com.izakfoster.vitro.pkg.ShaderValidator
import com.izakfoster.vitro.pkg.model.ImportError
import com.izakfoster.vitro.pkg.model.ImportWarning
import com.izakfoster.vitro.pkg.model.SourceExcerpt
import com.izakfoster.vitro.pkg.model.Stage
import com.izakfoster.vitro.ui.common.ImportSummaryEntry
import com.izakfoster.vitro.ui.common.buildImportErrorReport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@OptIn(ExperimentalCoroutinesApi::class)
class LibraryViewModelTest {

    private val testDispatcher = StandardTestDispatcher()
    private lateinit var tempRoot: File
    private lateinit var paths: VitroPaths
    private lateinit var packageStore: PackageStore
    private lateinit var presetStore: PresetStore
    private lateinit var wallpaperStatusStore: WallpaperStatusStore
    private val activeBroadcasts = ArrayList<Long>()
    private lateinit var activeConfigStore: ActiveConfigStore

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        tempRoot = Files.createTempDirectory("vitro_lib_vm_test").toFile()
        paths = VitroPaths(
            filesDir = File(tempRoot, "files").apply { mkdirs() },
            cacheDir = File(tempRoot, "cache").apply { mkdirs() },
        )
        packageStore = PackageStore(paths)
        presetStore = PresetStore(paths)
        wallpaperStatusStore = WallpaperStatusStore(paths)
        activeBroadcasts.clear()
        activeConfigStore = ActiveConfigStore(paths) { rev -> activeBroadcasts.add(rev) }
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        tempRoot.deleteRecursively()
    }

    @Test
    fun emptyStateSuppressesNoPackageSafeModeBanner() = runTest(testDispatcher) {
        wallpaperStatusStore.write(
            WallpaperStatus(
                appliedRevision = 1L,
                state = WallpaperState.SAFE_MODE,
                reason = WallpaperStatus.REASON_NO_PACKAGE,
            ),
            notify = false,
        )
        val vm = createViewModel(alwaysValidValidator())
        advanceUntilIdle()

        val state = vm.uiState.value
        assertTrue(state.packages.isEmpty())
        assertFalse(state.showStatusBanner)

        wallpaperStatusStore.write(
            WallpaperStatus(
                appliedRevision = 2L,
                state = WallpaperState.ERROR,
                reason = WallpaperStatus.REASON_CRASHED_ON_LOAD,
                packageId = "horizon.one",
                message = "Failed to compile",
            ),
            notify = false,
        )
        vm.refreshStatus()
        advanceUntilIdle()
        assertTrue(vm.uiState.value.showStatusBanner)
    }

    @Test
    fun singleCompileErrorOpensErrorDialogAndFormatsMarkdownReport() = runTest(testDispatcher) {
        val sampleSource = (1..14).joinToString("\n") { lineNo ->
            if (lineNo == 12) "    vec3 broken = missingSymbol;" else "// line $lineNo"
        }
        val compileError = ImportError(
            code = "E401",
            stage = Stage.COMPILE,
            message = "Fragment shader failed to compile.",
            file = "scene.frag",
            line = 12,
            column = 19,
            excerpt = SourceExcerpt.around(sampleSource, line = 12),
            rawLog = "ERROR: 0:12: 'missingSymbol' : undeclared identifier",
        )
        val vm = createViewModel(ShaderValidator { _, _, _ -> ShaderValidationOutcome.Invalid(compileError) })
        advanceUntilIdle()

        val archive = writeTestVtr("compile_err.vtr", id = "broken.pkg", name = "Broken", version = "1.0.0")
        vm.enqueueStagedImports(listOf(StagedImportItem.Ready("compile_err.vtr", archive)))
        advanceUntilIdle()

        val shown = vm.uiState.value.activeErrorDialog
        assertNotNull(shown)
        assertEquals("E401", shown!!.code)
        assertEquals(12, shown.line)
        assertNull(vm.uiState.value.importSummary)
        assertFalse(archive.exists())

        val markdown = buildImportErrorReport(
            error = shown,
            glRenderer = "Adreno 740",
            appVersion = "1.0.0-alpha01",
        )
        assertTrue(markdown.contains("`E401`"))
        assertTrue(markdown.contains("scene.frag:12:19"))
        assertTrue(markdown.contains("> 12 |"))
        assertTrue(markdown.contains("missingSymbol"))
        assertTrue(markdown.contains("Adreno 740"))
        assertTrue(markdown.contains("Vitro:** 1.0.0-alpha01"))
    }

    @Test
    fun multiSelectQueueProducesSummaryWithWarningsAndErrors() = runTest(testDispatcher) {
        val warning = ImportWarning(
            code = "W510",
            stage = Stage.REFLECT,
            message = "Parameter 'uUnused' is not used in shader.",
        )
        val failError = ImportError(
            code = "E401",
            stage = Stage.COMPILE,
            message = "Shader compile failed.",
            file = "scene.frag",
            line = 12,
        )
        val validator = ShaderValidator { manifest, _, _ ->
            when (manifest.id) {
                "warn.pkg" -> ShaderValidationOutcome.Valid(listOf(warning), 10.0, false)
                "bad.pkg" -> ShaderValidationOutcome.Invalid(failError)
                else -> ShaderValidationOutcome.Valid(emptyList(), 5.0, false)
            }
        }
        val vm = createViewModel(validator)
        advanceUntilIdle()

        val okVtr = writeTestVtr("ok.vtr", id = "good.pkg", name = "Good", version = "1.0.0")
        val warnVtr = writeTestVtr("warn.vtr", id = "warn.pkg", name = "Warn", version = "1.0.0")
        val badVtr = writeTestVtr("bad.vtr", id = "bad.pkg", name = "Bad", version = "1.0.0")
        val preFailed = StagedImportItem.PreFailed(
            displayName = "notes.txt",
            error = ImportError("E100", Stage.ARCHIVE, "Not a .vtr package."),
        )

        vm.enqueueStagedImports(
            listOf(
                StagedImportItem.Ready("ok.vtr", okVtr),
                StagedImportItem.Ready("warn.vtr", warnVtr),
                StagedImportItem.Ready("bad.vtr", badVtr),
                preFailed,
            ),
        )
        advanceUntilIdle()

        val summary = vm.uiState.value.importSummary
        assertNotNull(summary)
        assertEquals(4, summary!!.size)
        assertTrue(summary[0] is ImportSummaryEntry.Succeeded)
        assertEquals(1, (summary[1] as ImportSummaryEntry.Succeeded).warnings.size)
        assertEquals("W510", (summary[1] as ImportSummaryEntry.Succeeded).warnings.first().code)
        assertTrue(summary[2] is ImportSummaryEntry.Failed)
        assertEquals("E401", (summary[2] as ImportSummaryEntry.Failed).error.code)
        assertEquals("notes.txt", summary[3].label)

        vm.openErrorDialog((summary[2] as ImportSummaryEntry.Failed).error)
        assertEquals("E401", vm.uiState.value.activeErrorDialog?.code)
    }

    @Test
    fun replaceActivePackageBumpsActiveRevisionAndBroadcasts() = runTest(testDispatcher) {
        val mutated = ArrayList<String>()
        val vm = createViewModel(alwaysValidValidator(), onPackageMutated = { mutated.add(it) })
        advanceUntilIdle()

        val v1 = writeTestVtr("v1.vtr", id = "aurora.core", name = "Aurora", version = "1.0.0")
        vm.enqueueStagedImports(listOf(StagedImportItem.Ready("v1.vtr", v1)))
        advanceUntilIdle()

        activeConfigStore.write(ActiveConfig(packageId = "aurora.core"), notify = false)
        val initialRev = activeConfigStore.read()!!.revision
        activeBroadcasts.clear()

        val v2 = writeTestVtr("v2.vtr", id = "aurora.core", name = "Aurora", version = "2.0.0")
        vm.enqueueStagedImports(listOf(StagedImportItem.Ready("v2.vtr", v2)))
        advanceUntilIdle()

        val pending = vm.uiState.value.pendingReplace
        assertNotNull(pending)
        assertEquals("1.0.0", pending!!.existing.manifest.version)
        assertEquals("2.0.0", pending.incoming.version)
        assertTrue(pending.isActiveWallpaper)

        vm.confirmReplace()
        advanceUntilIdle()

        assertNull(vm.uiState.value.pendingReplace)
        assertEquals("2.0.0", packageStore.getInstalled("aurora.core")?.manifest?.version)
        assertEquals(initialRev + 1L, activeConfigStore.read()?.revision)
        assertEquals(listOf(initialRev + 1L), activeBroadcasts)
        assertTrue(mutated.contains("aurora.core"))
    }

    @Test
    fun deleteActivePackageClearsActiveConfigAndMarksPresetsOrphaned() = runTest(testDispatcher) {
        val vm = createViewModel(alwaysValidValidator())
        advanceUntilIdle()

        val v1 = writeTestVtr("v1.vtr", id = "solar.flare", name = "Solar", version = "1.0.0")
        vm.enqueueStagedImports(listOf(StagedImportItem.Ready("v1.vtr", v1)))
        advanceUntilIdle()

        val preset = presetStore.create(name = "Warm dusk", packageId = "solar.flare")
        activeConfigStore.write(ActiveConfig(packageId = "solar.flare"), notify = false)
        activeBroadcasts.clear()
        vm.refreshAll()
        advanceUntilIdle()

        assertFalse(vm.uiState.value.presets.single().isOrphaned)

        val installed = vm.uiState.value.packages.single()
        vm.requestDeletePackage(installed)
        vm.confirmDeletePackage()
        advanceUntilIdle()

        assertTrue(vm.uiState.value.packages.isEmpty())
        assertNull(activeConfigStore.read()?.packageId)
        assertEquals(1, activeBroadcasts.size)

        val orphanItem = vm.uiState.value.presets.single()
        assertTrue(orphanItem.isOrphaned)
        assertNull(orphanItem.packageName)

        vm.deletePreset(preset.id)
        advanceUntilIdle()
        assertTrue(vm.uiState.value.presets.isEmpty())
    }

    private fun createViewModel(
        validator: ShaderValidator,
        onPackageMutated: (String) -> Unit = {},
    ): LibraryViewModel {
        val importer = PackageImporter(
            paths = paths,
            store = packageStore,
            shaderValidator = validator,
        )
        return LibraryViewModel(
            packageStore = packageStore,
            packageImporter = importer,
            presetStore = presetStore,
            activeConfigStore = activeConfigStore,
            wallpaperStatusStore = wallpaperStatusStore,
            glRendererProvider = { "TestGL" },
            onPackageMutated = onPackageMutated,
            ioDispatcher = testDispatcher,
        )
    }

    private fun alwaysValidValidator(): ShaderValidator =
        ShaderValidator { _, _, _ -> ShaderValidationOutcome.Valid(emptyList(), 5.0, false) }

    private fun writeTestVtr(
        fileName: String,
        id: String,
        name: String,
        version: String,
    ): File {
        val target = File(paths.importCacheDir, fileName)
        target.parentFile?.mkdirs()
        val manifest = """
            {
              "schema": 1,
              "id": "$id",
              "name": "$name",
              "version": "$version",
              "author": "Vitro Tests"
            }
        """.trimIndent()
        val frag = """
            #version 300 es
            precision highp float;
            out vec4 fragColor;
            void main() {
                fragColor = vec4(0.1, 0.2, 0.3, 1.0);
            }
        """.trimIndent()
        ZipOutputStream(FileOutputStream(target)).use { zos ->
            zos.putNextEntry(ZipEntry("manifest.json"))
            zos.write(manifest.toByteArray(Charsets.UTF_8))
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("scene.frag"))
            zos.write(frag.toByteArray(Charsets.UTF_8))
            zos.closeEntry()
        }
        return target
    }
}
