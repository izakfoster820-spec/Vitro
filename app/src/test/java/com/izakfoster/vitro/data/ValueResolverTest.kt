package com.izakfoster.vitro.data

import com.izakfoster.vitro.pkg.model.BloomSpec
import com.izakfoster.vitro.pkg.model.BuiltInPreset
import com.izakfoster.vitro.pkg.model.ColorMath
import com.izakfoster.vitro.pkg.model.Manifest
import com.izakfoster.vitro.pkg.model.ParamSpec
import com.izakfoster.vitro.pkg.model.ParamValue
import com.izakfoster.vitro.pkg.model.PostOverrides
import com.izakfoster.vitro.pkg.model.PostSpec
import com.izakfoster.vitro.pkg.model.TonemapMode
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonUnquotedLiteral
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class ValueResolverTest {

    private val sampleManifest = Manifest(
        schema = 1,
        id = "event-horizon",
        name = "Event Horizon",
        version = "1.0.0",
        post = PostSpec(
            exposure = 1.0f,
            tonemap = TonemapMode.ACES,
            bloom = BloomSpec(
                enabled = true,
                threshold = 1.0f,
                knee = 0.5f,
                intensity = 0.6f,
                radius = 0.85f,
            ),
        ),
        params = listOf(
            ParamSpec.FloatParam(
                id = "pDiskGlow",
                label = "Disk glow",
                default = 1.2f,
                min = 0.0f,
                max = 4.0f,
                step = 0.01f,
            ),
            ParamSpec.ColorParam(
                id = "pDiskTint",
                label = "Disk tint",
                default = "#808080",
            ),
            ParamSpec.BoolParam(
                id = "pLensing",
                label = "Lensing",
                default = true,
            ),
            ParamSpec.EnumParam(
                id = "pStyle",
                label = "Style",
                default = "Interstellar",
                options = listOf("Interstellar", "Cold", "Infrared"),
            ),
        ),
        presets = listOf(
            BuiltInPreset(
                name = "Gargantua",
                values = mapOf(
                    "pDiskGlow" to JsonPrimitive(2.5),
                    "pDiskTint" to JsonPrimitive("#FFFFFF"),
                    "pLensing" to JsonPrimitive(false),
                    "pStyle" to JsonPrimitive("Cold"),
                ),
            ),
        ),
    )

    @Test
    fun resolvesManifestDefaultsWhenNoPresetOrOverridesGiven() {
        val resolved = ValueResolver.resolve(sampleManifest)

        assertEquals(ParamValue.FloatValue(1.2f), resolved.params["pDiskGlow"])
        assertEquals(ColorMath.srgbHexToLinear("#808080"), resolved.params["pDiskTint"])
        assertEquals(ParamValue.BoolValue(true), resolved.params["pLensing"])
        assertEquals(ParamValue.EnumValue(0), resolved.params["pStyle"])
        assertEquals(sampleManifest.post, resolved.post)
    }

    @Test
    fun appliesPrecedenceDefaultsThenBuiltInPresetThenUserOverrides() {
        val resolved = ValueResolver.resolve(
            manifest = sampleManifest,
            builtInPreset = sampleManifest.presets.first(),
            overrides = mapOf(
                "pDiskGlow" to JsonPrimitive(3), // integer literal accepted for float
                "pStyle" to JsonPrimitive("Infrared"),
            ),
            post = PostOverrides(
                exposure = 2.0f,
                bloomIntensity = 1.5f,
                bloomThreshold = 0.8f,
            ),
        )

        assertEquals(ParamValue.FloatValue(3.0f), resolved.params["pDiskGlow"])
        assertEquals(ColorMath.srgbHexToLinear("#FFFFFF"), resolved.params["pDiskTint"])
        assertEquals(ParamValue.BoolValue(false), resolved.params["pLensing"])
        assertEquals(ParamValue.EnumValue(2), resolved.params["pStyle"])
        assertEquals(2.0f, resolved.post.exposure, 1e-6f)
        assertEquals(1.5f, resolved.post.bloom.intensity, 1e-6f)
        assertEquals(0.8f, resolved.post.bloom.threshold, 1e-6f)
        // Untouched post fields come from manifest defaults
        assertEquals(TonemapMode.ACES, resolved.post.tonemap)
        assertEquals(0.85f, resolved.post.bloom.radius, 1e-6f)
    }

    @Test
    fun clampsOutOfRangeFloatsAndPostOverrides() {
        val resolved = ValueResolver.resolve(
            manifest = sampleManifest,
            overrides = mapOf(
                "pDiskGlow" to JsonPrimitive(99.0),
            ),
            post = PostOverrides(
                exposure = 50.0f,
                bloomIntensity = -2.0f,
                bloomThreshold = 100.0f,
            ),
        )

        assertEquals(ParamValue.FloatValue(4.0f), resolved.params["pDiskGlow"])
        assertEquals(8.0f, resolved.post.exposure, 1e-6f)
        assertEquals(0.0f, resolved.post.bloom.intensity, 1e-6f)
        assertEquals(16.0f, resolved.post.bloom.threshold, 1e-6f)

        val lowFloat = ValueResolver.resolve(
            manifest = sampleManifest,
            overrides = mapOf("pDiskGlow" to JsonPrimitive(-5.0)),
            post = PostOverrides(exposure = 0.01f),
        )
        assertEquals(ParamValue.FloatValue(0.0f), lowFloat.params["pDiskGlow"])
        assertEquals(0.1f, lowFloat.post.exposure, 1e-6f)
    }

    @Test
    fun dropsUnknownKeysWrongTypesNonFiniteNumbersAndUnknownEnumLabels() {
        val resolved = ValueResolver.resolve(
            manifest = sampleManifest,
            builtInPreset = sampleManifest.presets.first(),
            overrides = mapOf(
                "pUnknownKey" to JsonPrimitive(1.0),
                "pDiskGlow" to JsonPrimitive("1.5"), // string instead of number -> dropped
                "pDiskTint" to JsonPrimitive("#XYZ123"), // bad hex -> dropped
                "pLensing" to JsonPrimitive("true"), // string instead of bool -> dropped
                "pStyle" to JsonPrimitive("NonExistent"), // unknown enum label -> dropped
            ),
            post = PostOverrides(
                exposure = Float.NaN,
                bloomIntensity = Float.POSITIVE_INFINITY,
                bloomThreshold = Float.NEGATIVE_INFINITY,
            ),
        )

        assertFalse(resolved.params.containsKey("pUnknownKey"))
        // All invalid overrides fall back cleanly to the built-in preset layer
        assertEquals(ParamValue.FloatValue(2.5f), resolved.params["pDiskGlow"])
        assertEquals(ColorMath.srgbHexToLinear("#FFFFFF"), resolved.params["pDiskTint"])
        assertEquals(ParamValue.BoolValue(false), resolved.params["pLensing"])
        assertEquals(ParamValue.EnumValue(1), resolved.params["pStyle"])
        // Non-finite post overrides are ignored
        assertEquals(1.0f, resolved.post.exposure, 1e-6f)
        assertEquals(0.6f, resolved.post.bloom.intensity, 1e-6f)
        assertEquals(1.0f, resolved.post.bloom.threshold, 1e-6f)
    }

    @Test
    fun dropsOverflowingFloatNullObjectAndNumericEnumOverride() {
        val resolved = ValueResolver.resolve(
            manifest = sampleManifest,
            overrides = mapOf(
                "pDiskGlow" to JsonUnquotedLiteral("1e40"), // overflows Float to Infinity -> dropped
                "pDiskTint" to JsonNull,
                "pLensing" to JsonPrimitive(1), // int instead of bool -> dropped
                "pStyle" to JsonPrimitive(2), // index instead of label -> dropped
            ),
        )
        assertEquals(ParamValue.FloatValue(1.2f), resolved.params["pDiskGlow"])
        assertEquals(ColorMath.srgbHexToLinear("#808080"), resolved.params["pDiskTint"])
        assertEquals(ParamValue.BoolValue(true), resolved.params["pLensing"])
        assertEquals(ParamValue.EnumValue(0), resolved.params["pStyle"])

        val objOverride = ValueResolver.resolve(
            manifest = sampleManifest,
            overrides = mapOf("pDiskGlow" to JsonObject(emptyMap())),
        )
        assertEquals(ParamValue.FloatValue(1.2f), objOverride.params["pDiskGlow"])
    }
}
