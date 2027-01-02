package com.izakfoster.vitro.data

import com.izakfoster.vitro.core.VitroJson
import com.izakfoster.vitro.gl.PathPreference
import com.izakfoster.vitro.gl.TierProfile
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class VitroSettingsSerializationTest {

    @Test
    fun defaultsMatchStage25Contract() {
        val settings = VitroSettings()
        assertFalse(settings.autoAdaptive)
        assertEquals(PathPreference.AUTO, settings.preferredPath)
        assertEquals(VitroSettings.DEFAULT, settings)
    }

    @Test
    fun decodesLegacyJsonWithNeitherNewKeyUsingDefaults() {
        val legacyJson = """
            {
              "revision": 7,
              "tier": "ULTRA",
              "autoBattery": false,
              "gyroSensitivity": 1.4,
              "launcherScroll": false
            }
        """.trimIndent()

        val decoded = VitroJson.strict.decodeFromString<VitroSettings>(legacyJson)
        assertEquals(7L, decoded.revision)
        assertEquals(TierProfile.ULTRA, decoded.tier)
        assertFalse(decoded.autoBattery)
        assertEquals(1.4f, decoded.gyroSensitivity, 1e-6f)
        assertFalse(decoded.launcherScroll)
        assertFalse(decoded.autoAdaptive)
        assertEquals(PathPreference.AUTO, decoded.preferredPath)
    }

    @Test
    fun decodesLegacyJsonWithOnlyOneNewKey() {
        val onlyAutoAdaptive = """
            {
              "revision": 2,
              "tier": "BALANCED",
              "autoBattery": true,
              "gyroSensitivity": 1.0,
              "launcherScroll": true,
              "autoAdaptive": true
            }
        """.trimIndent()
        val decodedAuto = VitroJson.strict.decodeFromString<VitroSettings>(onlyAutoAdaptive)
        assertTrue(decodedAuto.autoAdaptive)
        assertEquals(PathPreference.AUTO, decodedAuto.preferredPath)

        val onlyPreferredPath = """
            {
              "revision": 3,
              "tier": "BATTERY",
              "autoBattery": true,
              "gyroSensitivity": 0.5,
              "launcherScroll": false,
              "preferredPath": "HIGH"
            }
        """.trimIndent()
        val decodedPath = VitroJson.strict.decodeFromString<VitroSettings>(onlyPreferredPath)
        assertFalse(decodedPath.autoAdaptive)
        assertEquals(PathPreference.HIGH, decodedPath.preferredPath)
    }

    @Test
    fun decodesAndRoundTripsAllExplicitValues() {
        for (path in PathPreference.entries) {
            for (adaptive in listOf(false, true)) {
                val input = """
                    {
                      "revision": 11,
                      "tier": "BALANCED",
                      "autoBattery": true,
                      "gyroSensitivity": 1.25,
                      "launcherScroll": true,
                      "autoAdaptive": $adaptive,
                      "preferredPath": "${path.name}"
                    }
                """.trimIndent()
                val decoded = VitroJson.strict.decodeFromString<VitroSettings>(input)
                assertEquals(adaptive, decoded.autoAdaptive)
                assertEquals(path, decoded.preferredPath)

                val encoded = VitroJson.strict.encodeToString(decoded)
                val roundTripped = VitroJson.strict.decodeFromString<VitroSettings>(encoded)
                assertEquals(decoded, roundTripped)
            }
        }
    }

    @Test(expected = SerializationException::class)
    fun strictDecodingRejectsUnknownKey() {
        val json = """
            {
              "revision": 1,
              "tier": "BALANCED",
              "autoBattery": true,
              "gyroSensitivity": 1.0,
              "launcherScroll": true,
              "autoAdaptive": false,
              "preferredPath": "AUTO",
              "unexpectedKey": 123
            }
        """.trimIndent()
        val decoded = VitroJson.strict.decodeFromString<VitroSettings>(json)
        fail("Expected SerializationException, got $decoded")
    }

    @Test(expected = SerializationException::class)
    fun strictDecodingRejectsInvalidPreferredPath() {
        val json = """
            {
              "revision": 1,
              "tier": "BALANCED",
              "autoBattery": true,
              "gyroSensitivity": 1.0,
              "launcherScroll": true,
              "autoAdaptive": false,
              "preferredPath": "MEDIUM"
            }
        """.trimIndent()
        val decoded = VitroJson.strict.decodeFromString<VitroSettings>(json)
        fail("Expected SerializationException, got $decoded")
    }
}
