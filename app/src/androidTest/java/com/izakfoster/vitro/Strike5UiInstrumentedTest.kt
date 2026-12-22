package com.izakfoster.vitro

import android.content.BroadcastReceiver
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.izakfoster.vitro.core.VitroActions
import com.izakfoster.vitro.core.VitroPaths
import com.izakfoster.vitro.data.ActiveConfigStore
import com.izakfoster.vitro.data.PresetStore
import com.izakfoster.vitro.data.SettingsStore
import com.izakfoster.vitro.data.WallpaperStatusStore
import com.izakfoster.vitro.gl.TierProfile
import com.izakfoster.vitro.pkg.GlValidator
import com.izakfoster.vitro.pkg.PackageImporter
import com.izakfoster.vitro.pkg.PackageStore
import com.izakfoster.vitro.signals.PowerGovernor
import com.izakfoster.vitro.ui.common.ThumbnailCache
import com.izakfoster.vitro.ui.library.LibraryScreen
import com.izakfoster.vitro.ui.library.LibraryViewModel
import com.izakfoster.vitro.ui.library.StagedImportItem
import com.izakfoster.vitro.ui.settings.SettingsScreen
import com.izakfoster.vitro.ui.settings.SettingsViewModel
import com.izakfoster.vitro.ui.theme.ObsidianTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Strike 5 Compose UI verification gate covering empty state, real GL compile error dialog +
 * Markdown report copy, package replace confirmation dialog, and atomic settings writes + reload broadcast.
 */
@RunWith(AndroidJUnit4::class)
class Strike5UiInstrumentedTest {

    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var targetContext: Context
    private lateinit var sandboxRoot: File
    private lateinit var paths: VitroPaths
    private lateinit var packageStore: PackageStore
    private lateinit var glValidator: GlValidator
    private lateinit var packageImporter: PackageImporter
    private lateinit var presetStore: PresetStore
    private lateinit var wallpaperStatusStore: WallpaperStatusStore
    private lateinit var activeConfigStore: ActiveConfigStore
    private lateinit var settingsStore: SettingsStore
    private lateinit var thumbnailCache: ThumbnailCache

    @Before
    fun setUp() {
        targetContext = InstrumentationRegistry.getInstrumentation().targetContext
        sandboxRoot = File(targetContext.cacheDir, "s5_ui_${UUID.randomUUID()}").apply { mkdirs() }
        paths = VitroPaths(
            filesDir = File(sandboxRoot, "files").apply { mkdirs() },
            cacheDir = File(sandboxRoot, "cache").apply { mkdirs() },
        )
        clearAppState()
        packageStore = PackageStore(paths)
        glValidator = GlValidator()
        packageImporter = PackageImporter(
            paths = paths,
            store = packageStore,
            shaderValidator = glValidator,
        )
        presetStore = PresetStore(paths)
        wallpaperStatusStore = WallpaperStatusStore(paths)
        activeConfigStore = ActiveConfigStore.withBroadcast(targetContext, paths)
        settingsStore = SettingsStore.withBroadcast(targetContext, paths)
        thumbnailCache = ThumbnailCache()
    }

    @After
    fun tearDown() {
        thumbnailCache.clear()
        clearAppState()
        sandboxRoot.deleteRecursively()
    }

    @Test
    fun emptyStateRendersAndImportActionIsReachable() {
        val vm = createLibraryViewModel()
        composeRule.setContent {
            ObsidianTheme {
                LibraryScreen(
                    viewModel = vm,
                    packageStore = packageStore,
                    paths = paths,
                    thumbnailCache = thumbnailCache,
                    gridColumns = 2,
                    horizontalPadding = 16.dp,
                    onOpenStudio = { _, _ -> },
                    onOpenSettings = {},
                )
            }
        }

        composeRule.onNodeWithText("No shader packages yet.").assertIsDisplayed()
        composeRule.onNodeWithText("Import").assertIsDisplayed()
    }

    @Test
    fun compileErrorLine12ShowsErrorDialogWithExcerptAndCopiesMarkdownReport() {
        val vm = createLibraryViewModel()
        composeRule.setContent {
            ObsidianTheme {
                LibraryScreen(
                    viewModel = vm,
                    packageStore = packageStore,
                    paths = paths,
                    thumbnailCache = thumbnailCache,
                    gridColumns = 2,
                    horizontalPadding = 16.dp,
                    onOpenStudio = { _, _ -> },
                    onOpenSettings = {},
                )
            }
        }

        val brokenVtr = zipAssetDir("vtr/compile_error_line_12", "compile_error_line_12.vtr")
        vm.enqueueStagedImports(listOf(StagedImportItem.Ready("compile_error_line_12.vtr", brokenVtr)))

        composeRule.waitUntil(timeoutMillis = 15_000L) {
            composeRule.onAllNodesWithText("Compile (E401)").fetchSemanticsNodes().isNotEmpty()
        }

        composeRule.onNodeWithText("Compile (E401)").assertIsDisplayed()
        composeRule.onNodeWithText("scene.frag:12", substring = true).assertIsDisplayed()
        composeRule.onNodeWithText("vec3 col = undeclaredIdentifier * 0.5;", substring = true)
            .assertIsDisplayed()

        composeRule.waitForIdle()
        composeRule.onNodeWithText("Copy report").performScrollTo().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Copied").assertIsDisplayed()

        val clipboardText = InstrumentationRegistry.getInstrumentation().let { inst ->
            val adopted = runCatching {
                inst.uiAutomation.adoptShellPermissionIdentity(
                    "android.permission.READ_CLIPBOARD_IN_BACKGROUND",
                )
                true
            }.getOrDefault(false)
            try {
                var text: String? = null
                val deadlineMs = System.currentTimeMillis() + 3_000L
                while (System.currentTimeMillis() <= deadlineMs) {
                    inst.runOnMainSync {
                        val cm = targetContext.getSystemService(ClipboardManager::class.java)
                        val clip = cm?.primaryClip
                        text = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString()
                    }
                    if (text != null) break
                    composeRule.waitForIdle()
                    Thread.sleep(100L)
                }
                text
            } finally {
                if (adopted) {
                    runCatching { inst.uiAutomation.dropShellPermissionIdentity() }
                }
            }
        }
        assertNotNull(clipboardText)
        assertTrue(clipboardText!!.contains("E401"))
        assertTrue(clipboardText.contains("12"))
        assertTrue(clipboardText.contains("Vitro"))
        assertTrue(clipboardText.contains("undeclaredIdentifier"))
    }

    @Test
    fun reimportingExistingPackageShowsReplaceConfirmDialogWithBothVersions() {
        val vm = createLibraryViewModel()
        composeRule.setContent {
            ObsidianTheme {
                LibraryScreen(
                    viewModel = vm,
                    packageStore = packageStore,
                    paths = paths,
                    thumbnailCache = thumbnailCache,
                    gridColumns = 2,
                    horizontalPadding = 16.dp,
                    onOpenStudio = { _, _ -> },
                    onOpenSettings = {},
                )
            }
        }

        val v1 = zipAssetDir("vtr/valid_min", "valid_min_v1.vtr")
        vm.enqueueStagedImports(listOf(StagedImportItem.Ready("valid_min_v1.vtr", v1)))
        composeRule.waitUntil(timeoutMillis = 20_000L) {
            packageStore.getInstalled("valid-min")?.manifest?.version == "1.0.0"
        }

        val v2 = zipAssetDir("vtr/valid_min", "valid_min_v2.vtr", manifestOverrideVersion = "1.1.0")
        vm.enqueueStagedImports(listOf(StagedImportItem.Ready("valid_min_v2.vtr", v2)))
        composeRule.waitUntil(timeoutMillis = 20_000L) {
            composeRule.onAllNodesWithText("Replace package?").fetchSemanticsNodes().isNotEmpty()
        }

        composeRule.onNode(
            hasText("v1.0.0") and hasAnyAncestor(isDialog()),
        ).assertIsDisplayed()
        composeRule.onNode(
            hasText("v1.1.0") and hasAnyAncestor(isDialog()),
        ).assertIsDisplayed()
        composeRule.onNode(
            hasText("Replace") and hasAnyAncestor(isDialog()),
        ).performClick()

        composeRule.waitUntil(timeoutMillis = 10_000L) {
            packageStore.getInstalled("valid-min")?.manifest?.version == "1.1.0"
        }
        assertEquals("1.1.0", packageStore.getInstalled("valid-min")?.manifest?.version)
    }

    @Test
    fun settingsChangesPersistAtomicallyAndEmitReloadConfigBroadcast() {
        val receivedScopes = ArrayList<String?>()
        val latch = CountDownLatch(2)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == VitroActions.ACTION_RELOAD_CONFIG) {
                    synchronized(receivedScopes) {
                        receivedScopes.add(intent.getStringExtra(VitroActions.EXTRA_SCOPE))
                    }
                    latch.countDown()
                }
            }
        }
        ContextCompat.registerReceiver(
            targetContext,
            receiver,
            IntentFilter(VitroActions.ACTION_RELOAD_CONFIG),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )

        try {
            val vm = SettingsViewModel(
                settingsStore = settingsStore,
                packageStore = packageStore,
                activeConfigStore = activeConfigStore,
                wallpaperStatusStore = wallpaperStatusStore,
                powerGovernor = PowerGovernor(),
                glRendererProvider = { null },
            )
            composeRule.setContent {
                ObsidianTheme {
                    SettingsScreen(
                        viewModel = vm,
                        packageStore = packageStore,
                        horizontalPadding = 16.dp,
                        onBack = {},
                    )
                }
            }

            composeRule.onNodeWithText("Ultra").performClick()
            composeRule.onNodeWithText("Launcher scroll").performScrollTo().performClick()
            // Wait for direct UI trigger + switch toggle broadcast
            assertTrue(
                "Timed out waiting for ACTION_RELOAD_CONFIG broadcasts; got $receivedScopes",
                latch.await(5L, TimeUnit.SECONDS),
            )
            assertEquals(TierProfile.ULTRA, settingsStore.read().tier)
            assertEquals(false, settingsStore.read().launcherScroll)
            assertTrue(paths.settingsFile.isFile)
            assertTrue(receivedScopes.all { it == VitroActions.SCOPE_SETTINGS })
        } finally {
            targetContext.unregisterReceiver(receiver)
        }
    }

    private fun createLibraryViewModel(): LibraryViewModel = LibraryViewModel(
        packageStore = packageStore,
        packageImporter = packageImporter,
        presetStore = presetStore,
        activeConfigStore = activeConfigStore,
        wallpaperStatusStore = wallpaperStatusStore,
        glRendererProvider = { glValidator.lastGlRenderer },
        onPackageMutated = { thumbnailCache.evictForPackage(it) },
    )

    private fun clearAppState() {
        paths.packagesDir.deleteRecursively()
        paths.presetsDir.deleteRecursively()
        paths.stateDir.deleteRecursively()
        paths.importCacheDir.deleteRecursively()
    }

    private fun zipAssetDir(
        assetDirPath: String,
        outputName: String,
        manifestOverrideVersion: String? = null,
    ): File {
        val testAssets = InstrumentationRegistry.getInstrumentation().context.assets
        val outFile = File(paths.importCacheDir, outputName)
        outFile.parentFile?.mkdirs()
        ZipOutputStream(FileOutputStream(outFile)).use { zos ->
            val files = testAssets.list(assetDirPath).orEmpty().sorted()
            for (name in files) {
                val full = "$assetDirPath/$name"
                var bytes = testAssets.open(full).use { it.readBytes() }
                if (name == "manifest.json" && manifestOverrideVersion != null) {
                    val replaced = String(bytes, Charsets.UTF_8)
                        .replace("\"1.0.0\"", "\"$manifestOverrideVersion\"")
                    bytes = replaced.toByteArray(Charsets.UTF_8)
                }
                zos.putNextEntry(ZipEntry(name))
                zos.write(bytes)
                zos.closeEntry()
            }
        }
        return outFile
    }
}
