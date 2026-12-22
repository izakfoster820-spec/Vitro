package com.izakfoster.vitro.data

import com.izakfoster.vitro.core.AtomicFile
import com.izakfoster.vitro.core.Clock
import com.izakfoster.vitro.core.VitroJson
import com.izakfoster.vitro.core.VitroPaths
import com.izakfoster.vitro.gl.TierProfile
import com.izakfoster.vitro.pkg.model.Manifest
import com.izakfoster.vitro.pkg.model.ParamSpec
import com.izakfoster.vitro.pkg.model.ParamValue
import com.izakfoster.vitro.pkg.model.PostOverrides
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class DataStoresTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class FakeClock(
        var nanos: Long = 0L,
        var millis: Long = 1_766_357_100_000L,
    ) : Clock {
        override fun monotonicNanos(): Long = nanos
        override fun currentTimeMillis(): Long = millis
    }

    private fun newPaths(): VitroPaths {
        return VitroPaths(
            filesDir = tempFolder.newFolder(),
            cacheDir = tempFolder.newFolder(),
        )
    }

    @Test
    fun simulatedCrashBeforeRenameLeavesPriorActiveAndSettingsReadable() {
        val paths = newPaths()
        val settingsStore = SettingsStore(paths)
        val activeStore = ActiveConfigStore(paths)

        val initialSettings = settingsStore.write(
            VitroSettings(tier = TierProfile.ULTRA, gyroSensitivity = 1.5f),
            notify = false,
        )
        val initialActive = activeStore.write(
            ActiveConfig(
                packageId = "event-horizon",
                values = mapOf("pDiskGlow" to JsonPrimitive(2.1)),
            ),
            notify = false,
        )

        assertThrows(IOException::class.java) {
            AtomicFile.write(paths.settingsFile) { out ->
                out.write("""{"revision":99,"tier":"BAT""".toByteArray())
                throw IOException("Crash before rename")
            }
        }
        assertThrows(IOException::class.java) {
            AtomicFile.write(paths.activeConfigFile) { out ->
                out.write("""{"revision":99,"packageId":"broken""".toByteArray())
                throw IOException("Crash before rename")
            }
        }

        assertEquals(initialSettings, settingsStore.read())
        assertEquals(initialActive, activeStore.read())
        assertFalse(File(paths.stateDir, "settings.json.tmp").exists())
        assertFalse(File(paths.stateDir, "active.json.tmp").exists())
    }

    @Test
    fun settingsStoreDefaultsRoundTripsMonotonicRevisionsAndBroadcastsAfterWrite() {
        val paths = newPaths()
        val events = mutableListOf<Pair<Long, TierProfile>>()
        val store = SettingsStore(paths) { rev ->
            // Broadcast must observe the already-committed file on disk.
            val onDisk = SettingsStore(paths).read()
            events.add(rev to onDisk.tier)
        }

        assertNull(store.readOrNull())
        assertEquals(
            VitroSettings(
                revision = 0L,
                tier = TierProfile.BALANCED,
                autoBattery = true,
                gyroSensitivity = 1.0f,
                launcherScroll = true,
            ),
            store.read(),
        )

        val w1 = store.write(
            VitroSettings(
                tier = TierProfile.BATTERY,
                autoBattery = false,
                gyroSensitivity = 0.75f,
                launcherScroll = false,
            ),
        )
        assertEquals(1L, w1.revision)
        assertEquals(w1, store.read())

        val w2 = store.update { it.copy(tier = TierProfile.ULTRA, gyroSensitivity = 1.25f) }
        assertEquals(2L, w2.revision)
        assertEquals(TierProfile.ULTRA, w2.tier)
        assertEquals(1.25f, w2.gyroSensitivity, 1e-6f)

        // Fresh store instance continues monotonic revisions from disk.
        val restarted = SettingsStore(paths)
        val w3 = restarted.write(VitroSettings(revision = 0L, tier = TierProfile.BALANCED), notify = false)
        assertEquals(3L, w3.revision)

        assertEquals(listOf(1L to TierProfile.BATTERY, 2L to TierProfile.ULTRA), events)

        val rawJson = VitroJson.strict.parseToJsonElement(paths.settingsFile.readText()).jsonObject
        assertEquals("BALANCED", rawJson["tier"]?.jsonPrimitive?.content)
        assertEquals(3L, rawJson["revision"]?.jsonPrimitive?.content?.toLong())
    }

    @Test
    fun settingsStoreSanitizesInvalidSensitivityAndFallsBackOnCorruptJson() {
        val paths = newPaths()
        val store = SettingsStore(paths)

        val nanWrite = store.write(VitroSettings(gyroSensitivity = Float.NaN), notify = false)
        assertEquals(1.0f, nanWrite.gyroSensitivity, 1e-6f)

        val negWrite = store.write(VitroSettings(gyroSensitivity = -2.0f), notify = false)
        assertEquals(0.0f, negWrite.gyroSensitivity, 1e-6f)

        paths.settingsFile.writeText("{not valid json")
        assertNull(store.readOrNull())
        assertEquals(VitroSettings.DEFAULT, store.read())
    }

    @Test
    fun activeConfigStoreRoundTripsResolvesWithValueResolverAndClears() {
        val paths = newPaths()
        val broadcasts = mutableListOf<Pair<Long, String?>>()
        val store = ActiveConfigStore(paths) { rev ->
            val onDisk = ActiveConfigStore(paths).read()
            broadcasts.add(rev to onDisk?.packageId)
        }

        assertNull(store.read())

        val written = store.write(
            ActiveConfig(
                packageId = "event-horizon",
                sourcePresetId = "preset-1",
                values = mapOf(
                    "pDiskGlow" to JsonPrimitive(2.5),
                    "pDiskTint" to JsonPrimitive("#FFFFFF"),
                    "pLensing" to JsonPrimitive(false),
                    "pStyle" to JsonPrimitive("Cold"),
                ),
                post = PostOverrides(
                    exposure = 1.3f,
                    bloomIntensity = 0.8f,
                    bloomThreshold = Float.NaN, // sanitized to null for strict JSON
                ),
            ),
        )
        assertEquals(1L, written.revision)
        assertNull(written.post.bloomThreshold)

        val roundTripped = ActiveConfigStore(paths).read()
        assertNotNull(roundTripped)
        assertEquals(written, roundTripped)

        // Confirm inline values feed directly into ValueResolver with enum-by-label support.
        val manifest = Manifest(
            schema = 1,
            id = "event-horizon",
            name = "Event Horizon",
            version = "1.0.0",
            params = listOf(
                ParamSpec.FloatParam(id = "pDiskGlow", label = "Glow", default = 1.0f, min = 0.0f, max = 4.0f),
                ParamSpec.ColorParam(id = "pDiskTint", label = "Tint", default = "#000000"),
                ParamSpec.BoolParam(id = "pLensing", label = "Lensing", default = true),
                ParamSpec.EnumParam(id = "pStyle", label = "Style", default = "Warm", options = listOf("Warm", "Cold")),
            ),
        )
        val resolved = ValueResolver.resolve(
            manifest = manifest,
            overrides = roundTripped!!.values,
            post = roundTripped.post,
        )
        assertEquals(ParamValue.FloatValue(2.5f), resolved.params["pDiskGlow"])
        assertEquals(ParamValue.BoolValue(false), resolved.params["pLensing"])
        assertEquals(ParamValue.EnumValue(1), resolved.params["pStyle"])
        assertEquals(1.3f, resolved.post.exposure, 1e-6f)
        assertEquals(0.8f, resolved.post.bloom.intensity, 1e-6f)

        // Passing an older revision still bumps strictly above disk revision.
        val bumped = ActiveConfigStore(paths).write(
            ActiveConfig(revision = 0L, packageId = "aurora-veil"),
            notify = false,
        )
        assertEquals(2L, bumped.revision)

        val cleared = store.clear()
        assertEquals(3L, cleared.revision)
        assertNull(cleared.packageId)
        assertTrue(cleared.values.isEmpty())

        assertEquals(listOf(1L to "event-horizon", 3L to null), broadcasts)

        paths.activeConfigFile.writeText("{corrupt")
        assertNull(store.read())
    }

    @Test
    fun wallpaperStatusStoreRoundTripsAllStatesAndBroadcastsAfterWrite() {
        val paths = newPaths()
        val clock = FakeClock(millis = 1_766_357_200_000L)
        val broadcasts = mutableListOf<Pair<Long, WallpaperState?>>()
        val store = WallpaperStatusStore(paths, clock = clock) { rev ->
            broadcasts.add(rev to WallpaperStatusStore(paths).read()?.state)
        }

        assertNull(store.read())

        for ((index, state) in WallpaperState.entries.withIndex()) {
            val rev = (index + 1).toLong()
            clock.millis = 1_766_357_200_000L + index * 1_000L
            val written = store.write(
                WallpaperStatus(
                    appliedRevision = rev,
                    state = state,
                    reason = if (state == WallpaperState.SAFE_MODE) WallpaperStatus.REASON_CRASHED_ON_LOAD else null,
                    packageId = "event-horizon",
                    message = "status-$state",
                    hdrFormat = "RGBA_16F",
                    glRenderer = "TestRenderer",
                ),
            )
            assertEquals(clock.millis, written.updatedAt)
            assertEquals(written, store.read())
        }

        assertEquals(
            WallpaperState.entries.mapIndexed { idx, state -> (idx + 1).toLong() to state },
            broadcasts,
        )

        paths.wallpaperStatusFile.writeText("{bad")
        assertNull(store.read())
    }

    @Test
    fun presetStoreSupportsCrudAndSafelyIgnoresCorruptFiles() {
        val paths = newPaths()
        val clock = FakeClock(millis = 1_000L)
        val ids = ArrayDeque(listOf("preset-a", "preset-b"))
        val store = PresetStore(paths, clock = clock, idGenerator = { ids.removeFirst() })

        assertTrue(store.listAll().isEmpty())

        val presetA = store.create(
            name = "Night drive",
            packageId = "event-horizon",
            uniformOverrides = mapOf(
                "pDiskGlow" to JsonPrimitive(2.1),
                "pDiskTint" to JsonPrimitive("#A0C8FF"),
                "pStyle" to JsonPrimitive("Cold"),
            ),
            post = PostOverrides(exposure = 1.1f, bloomIntensity = 0.8f, bloomThreshold = 1.0f),
        )
        assertEquals(UserPreset.SCHEMA_VERSION, presetA.schema)
        assertEquals(presetA, store.get("preset-a"))
        assertTrue(paths.presetFile("preset-a").isFile)

        clock.millis = 2_000L
        val presetB = store.create(
            name = "Calm mist",
            packageId = "aurora-veil",
            post = PostOverrides(exposure = Float.POSITIVE_INFINITY),
        )
        assertNull(presetB.post.exposure)

        // Inject invalid entries that listAll must skip without throwing.
        paths.presetsDir.mkdirs()
        File(paths.presetsDir, "corrupt.json").writeText("{not json")
        File(paths.presetsDir, "wrong-schema.json").writeText(
            """{"schema":2,"id":"wrong-schema","name":"Old","packageId":"event-horizon","createdAt":3000}""",
        )
        File(paths.presetsDir, "mismatch.json").writeText(
            """{"schema":1,"id":"other-id","name":"Mismatch","packageId":"event-horizon","createdAt":4000}""",
        )
        File(paths.presetsDir, "temp.json.tmp").writeText("{partial")
        File(paths.presetsDir, "subdir.json").mkdirs()

        assertEquals(listOf("preset-b", "preset-a"), store.listAll().map { it.id })
        assertEquals(listOf("preset-a"), store.listForPackage("event-horizon").map { it.id })
        assertNull(store.get("corrupt"))
        assertNull(store.get("wrong-schema"))
        assertNull(store.get("mismatch"))
        assertNull(store.get("../escape"))

        val renamed = store.rename("preset-a", "Deep night")
        assertEquals("Deep night", renamed?.name)
        assertEquals("Deep night", store.get("preset-a")?.name)

        assertTrue(store.delete("preset-a"))
        assertFalse(store.delete("preset-a"))
        assertFalse(store.delete("../escape"))
        assertNull(store.get("preset-a"))
        assertEquals(listOf("preset-b"), store.listAll().map { it.id })
    }
}
