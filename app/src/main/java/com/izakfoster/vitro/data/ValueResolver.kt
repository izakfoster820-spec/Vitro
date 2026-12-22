package com.izakfoster.vitro.data

import com.izakfoster.vitro.pkg.model.BuiltInPreset
import com.izakfoster.vitro.pkg.model.ColorMath
import com.izakfoster.vitro.pkg.model.Manifest
import com.izakfoster.vitro.pkg.model.ParamSpec
import com.izakfoster.vitro.pkg.model.ParamValue
import com.izakfoster.vitro.pkg.model.PostOverrides
import com.izakfoster.vitro.pkg.model.PostSpec
import com.izakfoster.vitro.pkg.model.StrictJsonPrimitives
import kotlinx.serialization.json.JsonElement

data class ResolvedValues(
    val params: Map<String, ParamValue>,
    val post: PostSpec,
)

/**
 * Pure value resolution shared by the UI and `:wallpaper` processes (§2.7).
 *
 * Precedence: manifest defaults <- built-in preset <- user overrides.
 * Unknown keys, wrong JSON types, non-finite floats, invalid hex colors, and unknown enum
 * labels are dropped silently; numeric values and post overrides are clamped to contract bounds.
 */
object ValueResolver {
    const val EXPOSURE_MIN: Float = 0.1f
    const val EXPOSURE_MAX: Float = 8.0f
    const val BLOOM_THRESHOLD_MIN: Float = 0.0f
    const val BLOOM_THRESHOLD_MAX: Float = 16.0f
    const val BLOOM_INTENSITY_MIN: Float = 0.0f
    const val BLOOM_INTENSITY_MAX: Float = 4.0f

    fun resolve(
        manifest: Manifest,
        builtInPreset: BuiltInPreset? = null,
        overrides: Map<String, JsonElement>? = null,
        post: PostOverrides? = null,
    ): ResolvedValues {
        val resolvedParams = LinkedHashMap<String, ParamValue>(manifest.params.size)
        val specsById = HashMap<String, ParamSpec>(manifest.params.size)

        // Layer 1: Manifest defaults
        for (spec in manifest.params) {
            specsById[spec.id] = spec
            resolvedParams[spec.id] = resolveDefault(spec)
        }

        // Layer 2: Built-in preset values
        if (builtInPreset != null) {
            applyLayer(resolvedParams, specsById, builtInPreset.values)
        }

        // Layer 3: User overrides
        if (overrides != null) {
            applyLayer(resolvedParams, specsById, overrides)
        }

        val resolvedPost = resolvePost(manifest.post, post)
        return ResolvedValues(
            params = resolvedParams,
            post = resolvedPost,
        )
    }

    private fun resolveDefault(spec: ParamSpec): ParamValue = when (spec) {
        is ParamSpec.FloatParam -> ParamValue.FloatValue(
            value = spec.default.coerceIn(spec.min, spec.max),
        )
        is ParamSpec.ColorParam -> ColorMath.srgbHexToLinear(spec.default)
        is ParamSpec.BoolParam -> ParamValue.BoolValue(spec.default)
        is ParamSpec.EnumParam -> ParamValue.EnumValue(
            index = spec.options.indexOf(spec.default).coerceAtLeast(0),
        )
    }

    private fun applyLayer(
        target: MutableMap<String, ParamValue>,
        specsById: Map<String, ParamSpec>,
        layer: Map<String, JsonElement>,
    ) {
        for ((key, element) in layer) {
            val spec = specsById[key] ?: continue
            val parsed = parseOverrideValue(spec, element) ?: continue
            target[key] = parsed
        }
    }

    private fun parseOverrideValue(spec: ParamSpec, element: JsonElement): ParamValue? = when (spec) {
        is ParamSpec.FloatParam -> {
            val f = StrictJsonPrimitives.asFiniteFloatOrNull(element) ?: return null
            ParamValue.FloatValue(f.coerceIn(spec.min, spec.max))
        }
        is ParamSpec.ColorParam -> {
            val hex = StrictJsonPrimitives.asStringOrNull(element) ?: return null
            if (!StrictJsonPrimitives.isValidHexColor(hex)) return null
            ColorMath.srgbHexToLinear(hex)
        }
        is ParamSpec.BoolParam -> {
            val b = StrictJsonPrimitives.asBooleanOrNull(element) ?: return null
            ParamValue.BoolValue(b)
        }
        is ParamSpec.EnumParam -> {
            val label = StrictJsonPrimitives.asStringOrNull(element) ?: return null
            val index = spec.options.indexOf(label)
            if (index < 0) return null
            ParamValue.EnumValue(index)
        }
    }

    private fun resolvePost(base: PostSpec, overrides: PostOverrides?): PostSpec {
        if (overrides == null) return base
        val exposure = overrides.exposure
            ?.takeIf { it.isFinite() }
            ?.coerceIn(EXPOSURE_MIN, EXPOSURE_MAX)
            ?: base.exposure
        val bloomIntensity = overrides.bloomIntensity
            ?.takeIf { it.isFinite() }
            ?.coerceIn(BLOOM_INTENSITY_MIN, BLOOM_INTENSITY_MAX)
            ?: base.bloom.intensity
        val bloomThreshold = overrides.bloomThreshold
            ?.takeIf { it.isFinite() }
            ?.coerceIn(BLOOM_THRESHOLD_MIN, BLOOM_THRESHOLD_MAX)
            ?: base.bloom.threshold
        return base.copy(
            exposure = exposure,
            bloom = base.bloom.copy(
                intensity = bloomIntensity,
                threshold = bloomThreshold,
            ),
        )
    }
}
