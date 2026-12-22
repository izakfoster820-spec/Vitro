package com.izakfoster.vitro.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class CoreInfraTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Serializable
    private data class StrictSample(
        val flag: Boolean = false,
        val count: Float = 1.0f,
    )

    @Test
    fun atomicFileWritesAndReplacesWithoutLeavingTempFile() {
        val dir = tempFolder.newFolder("state")
        val target = File(dir, "active.json")

        AtomicFile.writeText(target, """{"rev":1}""")
        assertEquals("""{"rev":1}""", target.readText())
        assertFalse(File(dir, "active.json.tmp").exists())

        AtomicFile.writeText(target, """{"rev":2}""")
        assertEquals("""{"rev":2}""", target.readText())
        assertFalse(File(dir, "active.json.tmp").exists())
    }

    @Test
    fun atomicFilePreservesPreviousTargetAndDeletesTmpWhenWriterFails() {
        val dir = tempFolder.newFolder("state_fail")
        val target = File(dir, "active.json")
        AtomicFile.writeText(target, """{"rev":1}""")

        val thrown = assertThrows(IOException::class.java) {
            AtomicFile.write(target) { out ->
                out.write("""{"rev":2""".toByteArray())
                throw IOException("Simulated crash mid-write")
            }
        }
        assertTrue(thrown.message.orEmpty().contains("Simulated crash"))
        assertEquals("""{"rev":1}""", target.readText())
        assertFalse(File(dir, "active.json.tmp").exists())
    }

    @Test
    fun vitroPathsMatchesBlueprintDirectoryLayoutAndRejectsUnsafePackageIds() {
        val filesDir = tempFolder.newFolder("files")
        val cacheDir = tempFolder.newFolder("cache")
        val paths = VitroPaths(filesDir = filesDir, cacheDir = cacheDir)

        assertEquals(File(filesDir, "packages"), paths.packagesDir)
        assertEquals(File(filesDir, "packages/.staging"), paths.stagingRootDir)
        assertEquals(File(filesDir, "packages/.trash"), paths.trashRootDir)
        assertEquals(File(filesDir, "presets"), paths.presetsDir)
        assertEquals(File(filesDir, "state"), paths.stateDir)
        assertEquals(File(filesDir, "state/validating.json"), paths.validatingSentinelFile)
        assertEquals(File(filesDir, "state/render_sentinel.json"), paths.renderSentinelFile)
        assertEquals(File(filesDir, "state/active.json"), paths.activeConfigFile)
        assertEquals(File(filesDir, "state/settings.json"), paths.settingsFile)
        assertEquals(File(filesDir, "state/wallpaper_status.json"), paths.wallpaperStatusFile)
        assertEquals(File(cacheDir, "import"), paths.importCacheDir)

        assertEquals(File(filesDir, "packages/event-horizon"), paths.packageDir("event-horizon"))

        for (badId in listOf("../escape", ".staging", "A_Upper", "ab", "a/b", "a\\b")) {
            assertThrows(IllegalArgumentException::class.java) {
                paths.packageDir(badId)
            }
        }
    }

    @Test
    fun vitroJsonStrictRejectsUnknownKeysUnquotedTokensAndSpecialFloats() {
        // Accepts integer literal for Float
        val decoded = VitroJson.strict.decodeFromString<StrictSample>("""{"flag":true,"count":2}""")
        assertEquals(StrictSample(flag = true, count = 2.0f), decoded)

        // Rejects unknown key (ignoreUnknownKeys = false)
        assertThrows(SerializationException::class.java) {
            val _ = VitroJson.strict.decodeFromString<StrictSample>("""{"flag":true,"extra":1}""")
        }

        // Rejects unquoted key (isLenient = false)
        assertThrows(SerializationException::class.java) {
            val _ = VitroJson.strict.decodeFromString<StrictSample>("""{flag:true}""")
        }

        // Rejects special floating point literals (allowSpecialFloatingPointValues = false)
        assertThrows(SerializationException::class.java) {
            val _ = VitroJson.strict.decodeFromString<StrictSample>("""{"count":NaN}""")
        }
        assertThrows(SerializationException::class.java) {
            val _ = VitroJson.strict.decodeFromString<StrictSample>("""{"count":Infinity}""")
        }
    }

    @Test
    fun vitroPathsPresetFileValidatesIdsAndVitroActionsMatchContract() {
        val filesDir = tempFolder.newFolder("files_presets")
        val cacheDir = tempFolder.newFolder("cache_presets")
        val paths = VitroPaths(filesDir = filesDir, cacheDir = cacheDir)

        val uuid = "7c1f9b2e-1a2b-4c3d-8e9f-001122334455"
        assertEquals(File(filesDir, "presets/$uuid.json"), paths.presetFile(uuid))
        assertEquals(File(filesDir, "presets/preset_1.json"), paths.presetFile("preset_1"))

        for (badId in listOf("", "../escape", "a/b", "a\\b", ".hidden", "has space", "bad.dot")) {
            assertThrows(IllegalArgumentException::class.java) {
                paths.presetFile(badId)
            }
        }

        assertEquals("com.izakfoster.vitro.action.RELOAD_CONFIG", VitroActions.ACTION_RELOAD_CONFIG)
        assertEquals("com.izakfoster.vitro.action.STATUS_UPDATED", VitroActions.ACTION_STATUS_UPDATED)
        assertEquals("com.izakfoster.vitro.extra.SCOPE", VitroActions.EXTRA_SCOPE)
        assertEquals("com.izakfoster.vitro.extra.REVISION", VitroActions.EXTRA_REVISION)
        assertEquals("active", VitroActions.SCOPE_ACTIVE)
        assertEquals("settings", VitroActions.SCOPE_SETTINGS)
    }
}
