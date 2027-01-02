package com.izakfoster.vitro.pkg

import com.izakfoster.vitro.core.VitroJson
import com.izakfoster.vitro.core.VitroPaths
import com.izakfoster.vitro.pkg.model.ImportError
import com.izakfoster.vitro.pkg.model.Manifest
import com.izakfoster.vitro.pkg.model.ParamSpec
import com.izakfoster.vitro.pkg.model.Stage
import com.izakfoster.vitro.pkg.model.StrictJsonPrimitives
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

sealed interface ManifestValidationResult {
    data class Valid(val manifest: Manifest) : ManifestValidationResult
    data class Invalid(val error: ImportError) : ManifestValidationResult
}

/**
 * Pure strict `manifest.json` validator (§2.2, Guardrail #4).
 *
 * Uses [VitroJson.strict] (`ignoreUnknownKeys = false`, `isLenient = false`,
 * `coerceInputValues = false`), validates strict JSON token types (accepting integer literals
 * for floats while rejecting quoted strings like `"true"` for bools or `"1.0"` for floats,
 * and rejecting `NaN`/`Infinity`/overflowing floats), and emits exact JSON paths in `E2xx`.
 */
object ManifestValidator {
    const val MIN_SUPPORTED_SCHEMA: Int = 1
    const val MAX_SUPPORTED_SCHEMA: Int = 2
    const val SCHEMA_V1: Int = 1
    const val SCHEMA_V2: Int = 2
    const val MAX_MANIFEST_BYTES: Int = 64 * 1024
    const val MAX_SLOT_TEXTURES: Int = 4
    const val MAX_TEXTURES: Int = 8
    const val MAX_PARAMS: Int = 32
    const val MAX_PRESETS: Int = 16

    private val TEXTURE_UNIFORM_REGEX = Regex("^t[A-Z][A-Za-z0-9]{0,30}$")
    private val TEXTURE_FILE_REGEX = Regex("^textures/[a-z0-9_-]{1,48}\\.(png|webp)$")
    private val SLOT_TEXTURE_PATH_REGEX = Regex("^(assets|textures)/[a-z0-9_-]{1,48}\\.(png|webp)$")
    private val PATH_SHADER_REGEX = Regex("^paths/[a-z0-9_-]{1,48}\\.frag$")
    private val PARAM_ID_REGEX = Regex("^p[A-Z][A-Za-z0-9]{0,30}$")

    private val ROOT_KEYS = setOf(
        "schema", "id", "name", "version", "author", "description", "license",
        "post", "textures", "params", "presets",
    )
    private val ROOT_KEYS_V2 = ROOT_KEYS + "paths"
    private val PATHS_KEYS = setOf("high", "lite")
    private val PATH_SPEC_KEYS = setOf("shader")
    private val POST_KEYS = setOf("exposure", "tonemap", "bloom")
    private val BLOOM_KEYS = setOf("enabled", "threshold", "knee", "intensity", "radius")
    private val SLOT_TEXTURE_KEYS = setOf("slot", "path", "filter", "wrap", "colorSpace", "mipmaps")
    private val LEGACY_TEXTURE_KEYS = setOf("uniform", "file", "colorSpace", "filter", "wrap", "mipmaps")
    private val FLOAT_PARAM_KEYS = setOf("id", "type", "label", "group", "default", "min", "max", "step")
    private val COLOR_PARAM_KEYS = setOf("id", "type", "label", "group", "default")
    private val BOOL_PARAM_KEYS = setOf("id", "type", "label", "group", "default")
    private val ENUM_PARAM_KEYS = setOf("id", "type", "label", "group", "default", "options")
    private val PRESET_KEYS = setOf("name", "values")

    private val TONEMAP_VALUES = setOf("aces", "filmic")
    private val COLOR_SPACE_VALUES = setOf("srgb", "linear")
    private val FILTER_VALUES = setOf("linear", "nearest")
    private val WRAP_VALUES = setOf("repeat", "clamp", "mirror")

    fun validate(
        manifestBytes: ByteArray,
        availableFiles: Set<String>? = null,
    ): ManifestValidationResult {
        if (manifestBytes.size > MAX_MANIFEST_BYTES) {
            return invalid("E203", "manifest.json exceeds the 64 KB limit.")
        }

        val text = decodeStrictUtf8(manifestBytes)
            ?: return invalid("E203", "manifest.json is not valid UTF-8.")

        val rootElement = try {
            VitroJson.strict.parseToJsonElement(text)
        } catch (e: SerializationException) {
            return invalid("E200", "Invalid JSON syntax in manifest.json.", rawLog = e.message)
        } catch (e: IllegalArgumentException) {
            return invalid("E200", "Invalid JSON syntax in manifest.json.", rawLog = e.message)
        }

        val root = rootElement as? JsonObject
            ?: return invalid("E200", "manifest.json root must be a JSON object.")

        // 1. Validate schema version FIRST so schema > MAX_SUPPORTED_SCHEMA reports E201 even if newer schemas add keys.
        val schemaVal = StrictJsonPrimitives.asIntOrNull(root["schema"])
            ?: return invalid("E201", "schema: required integer schema version is missing or invalid.", jsonPath = "schema")
        if (schemaVal > MAX_SUPPORTED_SCHEMA) {
            return invalid(
                "E201",
                "schema: manifest schema $schemaVal requires a newer version of Vitro.",
                jsonPath = "schema",
            )
        }
        if (schemaVal < MIN_SUPPORTED_SCHEMA) {
            return invalid(
                "E201",
                "schema: unsupported manifest schema $schemaVal (expected $MIN_SUPPORTED_SCHEMA..$MAX_SUPPORTED_SCHEMA).",
                jsonPath = "schema",
            )
        }

        // 2. Reject unknown root keys (E202). Schema 1 continues to reject "paths".
        val allowedRootKeys = if (schemaVal == SCHEMA_V2) ROOT_KEYS_V2 else ROOT_KEYS
        findUnknownKey(root, allowedRootKeys)?.let { key ->
            return invalid("E202", "Unknown key '$key' in manifest.json.", jsonPath = key)
        }

        // 3. Validate metadata fields (E204).
        validateMetadata(root)?.let { return ManifestValidationResult.Invalid(it) }

        // 4. Validate optional post section (E202 / E205).
        validatePost(root["post"])?.let { return ManifestValidationResult.Invalid(it) }

        // 5. Validate optional textures array (E202 / E209).
        validateTextures(root["textures"], availableFiles)?.let { return ManifestValidationResult.Invalid(it) }

        // 6. Validate optional params array (E202 / E206 / E207).
        val declaredParams = LinkedHashMap<String, DeclaredParamInfo>()
        validateParams(root["params"], declaredParams)?.let { return ManifestValidationResult.Invalid(it) }

        // 7. Validate optional presets array (E202 / E208).
        validatePresets(root["presets"], declaredParams)?.let { return ManifestValidationResult.Invalid(it) }

        // 8. Validate schema-specific shader/path requirements.
        if (schemaVal == SCHEMA_V1) {
            if (availableFiles != null) {
                if ("scene.frag" !in availableFiles) {
                    return ManifestValidationResult.Invalid(
                        ImportError(
                            code = "E108",
                            stage = Stage.ARCHIVE,
                            message = "Required file 'scene.frag' is missing from schema 1 archive.",
                            file = "scene.frag",
                        ),
                    )
                }
                val unexpectedPathFile = availableFiles.firstOrNull { it.startsWith("paths/") }
                if (unexpectedPathFile != null) {
                    return ManifestValidationResult.Invalid(
                        ImportError(
                            code = "E104",
                            stage = Stage.ARCHIVE,
                            message = "Unexpected path shader '$unexpectedPathFile' is not allowed in a schema 1 package.",
                            file = unexpectedPathFile,
                        ),
                    )
                }
            }
        } else {
            validatePaths(root["paths"], availableFiles)?.let { return ManifestValidationResult.Invalid(it) }
        }

        // 9. Decode into @Serializable Manifest using strict Json to guarantee model parity.
        val manifest = try {
            VitroJson.strict.decodeFromJsonElement<Manifest>(root)
        } catch (e: SerializationException) {
            return invalid("E200", "Failed to decode manifest.json: ${e.message ?: "serialization error"}.", rawLog = e.message)
        }

        // Verify ParamSpec invariants on decoded model as a belt-and-suspenders safeguard.
        for ((index, param) in manifest.params.withIndex()) {
            if (param is ParamSpec.FloatParam && (!param.default.isFinite() || !param.min.isFinite() || !param.max.isFinite())) {
                return invalid("E206", "params[$index]: non-finite float value.", jsonPath = "params[$index]")
            }
        }

        return ManifestValidationResult.Valid(manifest)
    }

    private data class DeclaredParamInfo(
        val type: String,
        val min: Float = 0f,
        val max: Float = 0f,
        val options: Set<String> = emptySet(),
    )

    private fun validateMetadata(root: JsonObject): ImportError? {
        val id = StrictJsonPrimitives.asStringOrNull(root["id"])
            ?: return error("E204", "id: required string package id is missing or invalid.", jsonPath = "id")
        if (!VitroPaths.PACKAGE_ID_REGEX.matches(id)) {
            return error("E204", "id: '$id' must match ^[a-z0-9][a-z0-9._-]{2,63}\$.", jsonPath = "id")
        }

        val name = StrictJsonPrimitives.asStringOrNull(root["name"])
            ?: return error("E204", "name: required string is missing or invalid.", jsonPath = "name")
        if (name.isBlank() || name.length > 48) {
            return error("E204", "name: must be 1..48 non-blank characters.", jsonPath = "name")
        }

        val version = StrictJsonPrimitives.asStringOrNull(root["version"])
            ?: return error("E204", "version: required string is missing or invalid.", jsonPath = "version")
        if (version.isBlank() || version.length > 16) {
            return error("E204", "version: must be 1..16 non-blank characters.", jsonPath = "version")
        }

        validateOptionalString(root, "author", maxLen = null)?.let { return it }
        validateOptionalString(root, "description", maxLen = 280)?.let { return it }
        validateOptionalString(root, "license", maxLen = null)?.let { return it }

        return null
    }

    private fun validateOptionalString(obj: JsonObject, key: String, maxLen: Int?): ImportError? {
        val elem = obj[key] ?: return null
        if (elem is JsonNull) return null
        val s = StrictJsonPrimitives.asStringOrNull(elem)
            ?: return error("E204", "$key: must be a string.", jsonPath = key)
        if (maxLen != null && s.length > maxLen) {
            return error("E204", "$key: length ${s.length} exceeds maximum $maxLen characters.", jsonPath = key)
        }
        return null
    }

    private fun validatePost(element: JsonElement?): ImportError? {
        if (element == null) return null
        val obj = element as? JsonObject
            ?: return error("E205", "post: must be a JSON object.", jsonPath = "post")

        findUnknownKey(obj, POST_KEYS)?.let { key ->
            return error("E202", "post.$key: unknown key.", jsonPath = "post.$key")
        }

        obj["exposure"]?.let { exp ->
            val f = StrictJsonPrimitives.asFiniteFloatOrNull(exp)
                ?: return error("E205", "post.exposure: must be a finite number.", jsonPath = "post.exposure")
            if (f < 0.1f || f > 8.0f) {
                return error("E205", "post.exposure: $f must be in [0.1, 8.0].", jsonPath = "post.exposure")
            }
        }

        obj["tonemap"]?.let { tm ->
            val s = StrictJsonPrimitives.asStringOrNull(tm)
            if (s == null || s !in TONEMAP_VALUES) {
                return error("E205", "post.tonemap: must be 'aces' or 'filmic'.", jsonPath = "post.tonemap")
            }
        }

        obj["bloom"]?.let { bloomEl ->
            val bloom = bloomEl as? JsonObject
                ?: return error("E205", "post.bloom: must be a JSON object.", jsonPath = "post.bloom")
            findUnknownKey(bloom, BLOOM_KEYS)?.let { key ->
                return error("E202", "post.bloom.$key: unknown key.", jsonPath = "post.bloom.$key")
            }
            bloom["enabled"]?.let { en ->
                if (StrictJsonPrimitives.asBooleanOrNull(en) == null) {
                    return error("E205", "post.bloom.enabled: must be a boolean.", jsonPath = "post.bloom.enabled")
                }
            }
            validateOptionalFloatRange(bloom, "threshold", 0f, 16f, "post.bloom.threshold", "E205")?.let { return it }
            validateOptionalFloatRange(bloom, "knee", 0f, 1f, "post.bloom.knee", "E205")?.let { return it }
            validateOptionalFloatRange(bloom, "intensity", 0f, 4f, "post.bloom.intensity", "E205")?.let { return it }
            validateOptionalFloatRange(bloom, "radius", 0f, 1f, "post.bloom.radius", "E205")?.let { return it }
        }

        return null
    }

    private fun validateTextures(element: JsonElement?, availableFiles: Set<String>?): ImportError? {
        if (element == null) return null
        val arr = element as? JsonArray
            ?: return error("E209", "textures: must be a JSON array.", jsonPath = "textures")

        var mode: String? = null
        val seenSlots = HashSet<Int>(arr.size)
        val seenUniforms = HashSet<String>(arr.size)

        for ((i, item) in arr.withIndex()) {
            val prefix = "textures[$i]"
            val obj = item as? JsonObject
                ?: return error("E209", "$prefix: must be a JSON object.", jsonPath = prefix)

            val itemMode = if ("slot" in obj || "path" in obj) "slot" else "legacy"
            if (mode == null) {
                mode = itemMode
                val maxAllowed = if (mode == "slot") MAX_SLOT_TEXTURES else MAX_TEXTURES
                if (arr.size > maxAllowed) {
                    return error(
                        "E209",
                        "textures: maximum $maxAllowed textures allowed (found ${arr.size}).",
                        jsonPath = "textures",
                    )
                }
            } else if (mode != itemMode) {
                return error(
                    "E209",
                    "$prefix: cannot mix slot-based (slot/path) and legacy (uniform/file) texture declarations in the same manifest.",
                    jsonPath = prefix,
                )
            }

            if (itemMode == "slot") {
                findUnknownKey(obj, SLOT_TEXTURE_KEYS)?.let { key ->
                    return error("E202", "$prefix.$key: unknown key.", jsonPath = "$prefix.$key")
                }

                val slot = StrictJsonPrimitives.asIntOrNull(obj["slot"])
                    ?: return error("E209", "$prefix.slot: required integer slot (0..3) is missing or invalid.", jsonPath = "$prefix.slot")
                if (slot !in 0 until MAX_SLOT_TEXTURES) {
                    return error("E209", "$prefix.slot: slot $slot must be in 0..${MAX_SLOT_TEXTURES - 1}.", jsonPath = "$prefix.slot")
                }
                if (!seenSlots.add(slot)) {
                    return error("E209", "$prefix.slot: duplicate texture slot $slot.", jsonPath = "$prefix.slot")
                }

                val path = StrictJsonPrimitives.asStringOrNull(obj["path"])
                    ?: return error("E209", "$prefix.path: required string is missing or invalid.", jsonPath = "$prefix.path")
                if (path.contains("..") || path.contains('\\') || path.indexOf('\u0000') >= 0 || path.startsWith("/")) {
                    return error("E209", "$prefix.path: unsafe texture path '$path'.", jsonPath = "$prefix.path")
                }
                if (!SLOT_TEXTURE_PATH_REGEX.matches(path)) {
                    return error("E209", "$prefix.path: '$path' must be a PNG or WebP directly under assets/ or textures/.", jsonPath = "$prefix.path")
                }
                if (availableFiles != null && path !in availableFiles) {
                    return error("E209", "$prefix.path: referenced texture '$path' does not exist in archive.", jsonPath = "$prefix.path")
                }

                obj["colorSpace"]?.let { cs ->
                    val v = StrictJsonPrimitives.asStringOrNull(cs)
                    if (v == null || v !in COLOR_SPACE_VALUES) {
                        return error("E209", "$prefix.colorSpace: must be 'srgb' or 'linear'.", jsonPath = "$prefix.colorSpace")
                    }
                }
                obj["filter"]?.let { flt ->
                    val v = StrictJsonPrimitives.asStringOrNull(flt)
                    if (v == null || v !in FILTER_VALUES) {
                        return error("E209", "$prefix.filter: must be 'linear' or 'nearest'.", jsonPath = "$prefix.filter")
                    }
                }
                obj["wrap"]?.let { wrap ->
                    val v = StrictJsonPrimitives.asStringOrNull(wrap)
                    if (v == null || v !in WRAP_VALUES) {
                        return error("E209", "$prefix.wrap: must be 'repeat', 'clamp', or 'mirror'.", jsonPath = "$prefix.wrap")
                    }
                }
                obj["mipmaps"]?.let { mips ->
                    if (StrictJsonPrimitives.asBooleanOrNull(mips) == null) {
                        return error("E209", "$prefix.mipmaps: must be a boolean.", jsonPath = "$prefix.mipmaps")
                    }
                }
            } else {
                findUnknownKey(obj, LEGACY_TEXTURE_KEYS)?.let { key ->
                    return error("E202", "$prefix.$key: unknown key.", jsonPath = "$prefix.$key")
                }

                val uniform = StrictJsonPrimitives.asStringOrNull(obj["uniform"])
                    ?: return error("E209", "$prefix.uniform: required string is missing or invalid.", jsonPath = "$prefix.uniform")
                if (!TEXTURE_UNIFORM_REGEX.matches(uniform)) {
                    return error("E209", "$prefix.uniform: '$uniform' must match ^t[A-Z][A-Za-z0-9]{0,30}\$.", jsonPath = "$prefix.uniform")
                }
                if (!seenUniforms.add(uniform)) {
                    return error("E209", "$prefix.uniform: duplicate texture uniform '$uniform'.", jsonPath = "$prefix.uniform")
                }

                val file = StrictJsonPrimitives.asStringOrNull(obj["file"])
                    ?: return error("E209", "$prefix.file: required string is missing or invalid.", jsonPath = "$prefix.file")
                if (!TEXTURE_FILE_REGEX.matches(file)) {
                    return error("E209", "$prefix.file: '$file' must be a PNG or WebP directly under textures/.", jsonPath = "$prefix.file")
                }
                if (availableFiles != null && file !in availableFiles) {
                    return error("E209", "$prefix.file: referenced texture '$file' does not exist in archive.", jsonPath = "$prefix.file")
                }

                val colorSpace = StrictJsonPrimitives.asStringOrNull(obj["colorSpace"])
                if (colorSpace == null || colorSpace !in COLOR_SPACE_VALUES) {
                    return error("E209", "$prefix.colorSpace: required 'srgb' or 'linear'.", jsonPath = "$prefix.colorSpace")
                }

                obj["filter"]?.let { flt ->
                    val v = StrictJsonPrimitives.asStringOrNull(flt)
                    if (v == null || v !in FILTER_VALUES) {
                        return error("E209", "$prefix.filter: must be 'linear' or 'nearest'.", jsonPath = "$prefix.filter")
                    }
                }
                obj["wrap"]?.let { wrap ->
                    val v = StrictJsonPrimitives.asStringOrNull(wrap)
                    if (v == null || v !in WRAP_VALUES) {
                        return error("E209", "$prefix.wrap: must be 'repeat', 'clamp', or 'mirror'.", jsonPath = "$prefix.wrap")
                    }
                }
                obj["mipmaps"]?.let { mips ->
                    if (StrictJsonPrimitives.asBooleanOrNull(mips) == null) {
                        return error("E209", "$prefix.mipmaps: must be a boolean.", jsonPath = "$prefix.mipmaps")
                    }
                }
            }
        }
        return null
    }

    private fun validateParams(
        element: JsonElement?,
        declaredParams: MutableMap<String, DeclaredParamInfo>,
    ): ImportError? {
        if (element == null) return null
        val arr = element as? JsonArray
            ?: return error("E206", "params: must be a JSON array.", jsonPath = "params")
        if (arr.size > MAX_PARAMS) {
            return error("E206", "params: maximum $MAX_PARAMS parameters allowed (found ${arr.size}).", jsonPath = "params")
        }

        for ((i, item) in arr.withIndex()) {
            val prefix = "params[$i]"
            val obj = item as? JsonObject
                ?: return error("E206", "$prefix: must be a JSON object.", jsonPath = prefix)

            val type = StrictJsonPrimitives.asStringOrNull(obj["type"])
                ?: return error("E206", "$prefix.type: required string ('float', 'color', 'bool', or 'enum').", jsonPath = "$prefix.type")

            val allowedKeys = when (type) {
                "float" -> FLOAT_PARAM_KEYS
                "color" -> COLOR_PARAM_KEYS
                "bool" -> BOOL_PARAM_KEYS
                "enum" -> ENUM_PARAM_KEYS
                else -> return error("E206", "$prefix.type: unsupported parameter type '$type'.", jsonPath = "$prefix.type")
            }

            findUnknownKey(obj, allowedKeys)?.let { key ->
                return error("E202", "$prefix.$key: unknown key for '$type' parameter.", jsonPath = "$prefix.$key")
            }

            val id = StrictJsonPrimitives.asStringOrNull(obj["id"])
                ?: return error("E206", "$prefix.id: required string is missing or invalid.", jsonPath = "$prefix.id")
            if (!PARAM_ID_REGEX.matches(id)) {
                return error("E206", "$prefix.id: '$id' must match ^p[A-Z][A-Za-z0-9]{0,30}\$.", jsonPath = "$prefix.id")
            }
            if (declaredParams.containsKey(id)) {
                return error("E206", "$prefix.id: duplicate parameter id '$id'.", jsonPath = "$prefix.id")
            }

            val label = StrictJsonPrimitives.asStringOrNull(obj["label"])
                ?: return error("E206", "$prefix.label: required string is missing or invalid.", jsonPath = "$prefix.label")
            if (label.isBlank() || label.length > 32) {
                return error("E206", "$prefix.label: must be 1..32 non-blank characters.", jsonPath = "$prefix.label")
            }

            obj["group"]?.let { grp ->
                if (grp !is JsonNull) {
                    val g = StrictJsonPrimitives.asStringOrNull(grp)
                        ?: return error("E206", "$prefix.group: must be a string.", jsonPath = "$prefix.group")
                    if (g.isBlank() || g.length > 24) {
                        return error("E206", "$prefix.group: must be 1..24 non-blank characters.", jsonPath = "$prefix.group")
                    }
                }
            }

            when (type) {
                "float" -> {
                    val min = StrictJsonPrimitives.asFiniteFloatOrNull(obj["min"])
                        ?: return error("E206", "$prefix.min: required finite number.", jsonPath = "$prefix.min")
                    val max = StrictJsonPrimitives.asFiniteFloatOrNull(obj["max"])
                        ?: return error("E206", "$prefix.max: required finite number.", jsonPath = "$prefix.max")
                    if (min >= max) {
                        return error("E206", "$prefix.max: max ($max) must be strictly greater than min ($min).", jsonPath = "$prefix.max")
                    }
                    val def = StrictJsonPrimitives.asFiniteFloatOrNull(obj["default"])
                        ?: return error("E206", "$prefix.default: required finite number.", jsonPath = "$prefix.default")
                    if (def < min || def > max) {
                        return error("E206", "$prefix.default: $def is outside [$min, $max].", jsonPath = "$prefix.default")
                    }
                    obj["step"]?.let { stepEl ->
                        if (stepEl !is JsonNull) {
                            val step = StrictJsonPrimitives.asFiniteFloatOrNull(stepEl)
                                ?: return error("E206", "$prefix.step: must be a finite number.", jsonPath = "$prefix.step")
                            if (step <= 0f) {
                                return error("E206", "$prefix.step: must be greater than 0.", jsonPath = "$prefix.step")
                            }
                        }
                    }
                    declaredParams[id] = DeclaredParamInfo(type = "float", min = min, max = max)
                }

                "color" -> {
                    val def = StrictJsonPrimitives.asStringOrNull(obj["default"])
                    if (def == null || !StrictJsonPrimitives.isValidHexColor(def)) {
                        return error("E206", "$prefix.default: required sRGB hex color '#RRGGBB'.", jsonPath = "$prefix.default")
                    }
                    declaredParams[id] = DeclaredParamInfo(type = "color")
                }

                "bool" -> {
                    if (StrictJsonPrimitives.asBooleanOrNull(obj["default"]) == null) {
                        return error("E206", "$prefix.default: required boolean literal.", jsonPath = "$prefix.default")
                    }
                    declaredParams[id] = DeclaredParamInfo(type = "bool")
                }

                "enum" -> {
                    val optionsEl = obj["options"] as? JsonArray
                        ?: return error("E207", "$prefix.options: required array of 2..12 option strings.", jsonPath = "$prefix.options")
                    if (optionsEl.size < 2 || optionsEl.size > 12) {
                        return error("E207", "$prefix.options: must contain 2..12 options (found ${optionsEl.size}).", jsonPath = "$prefix.options")
                    }
                    val seenOptions = LinkedHashSet<String>(optionsEl.size)
                    for ((j, optEl) in optionsEl.withIndex()) {
                        val opt = StrictJsonPrimitives.asStringOrNull(optEl)
                            ?: return error("E207", "$prefix.options[$j]: option must be a string.", jsonPath = "$prefix.options[$j]")
                        if (opt.isBlank() || opt.length > 24) {
                            return error("E207", "$prefix.options[$j]: option must be 1..24 non-blank characters.", jsonPath = "$prefix.options[$j]")
                        }
                        if (!seenOptions.add(opt)) {
                            return error("E207", "$prefix.options[$j]: duplicate enum option '$opt'.", jsonPath = "$prefix.options[$j]")
                        }
                    }
                    val def = StrictJsonPrimitives.asStringOrNull(obj["default"])
                        ?: return error("E207", "$prefix.default: required enum option string.", jsonPath = "$prefix.default")
                    if (def !in seenOptions) {
                        return error("E207", "$prefix.default: '$def' is not in options.", jsonPath = "$prefix.default")
                    }
                    declaredParams[id] = DeclaredParamInfo(type = "enum", options = seenOptions)
                }
            }
        }
        return null
    }

    private fun validatePresets(
        element: JsonElement?,
        declaredParams: Map<String, DeclaredParamInfo>,
    ): ImportError? {
        if (element == null) return null
        val arr = element as? JsonArray
            ?: return error("E208", "presets: must be a JSON array.", jsonPath = "presets")
        if (arr.size > MAX_PRESETS) {
            return error("E208", "presets: maximum $MAX_PRESETS presets allowed (found ${arr.size}).", jsonPath = "presets")
        }

        val seenNames = HashSet<String>(arr.size)
        for ((i, item) in arr.withIndex()) {
            val prefix = "presets[$i]"
            val obj = item as? JsonObject
                ?: return error("E208", "$prefix: must be a JSON object.", jsonPath = prefix)
            findUnknownKey(obj, PRESET_KEYS)?.let { key ->
                return error("E202", "$prefix.$key: unknown key.", jsonPath = "$prefix.$key")
            }

            val name = StrictJsonPrimitives.asStringOrNull(obj["name"])
                ?: return error("E208", "$prefix.name: required non-blank string.", jsonPath = "$prefix.name")
            if (name.isBlank() || name.length > 48) {
                return error("E208", "$prefix.name: must be 1..48 non-blank characters.", jsonPath = "$prefix.name")
            }
            if (!seenNames.add(name)) {
                return error("E208", "$prefix.name: duplicate preset name '$name'.", jsonPath = "$prefix.name")
            }

            val valuesObj = obj["values"] as? JsonObject
                ?: return error("E208", "$prefix.values: required JSON object.", jsonPath = "$prefix.values")

            for ((paramId, valueEl) in valuesObj) {
                val valuePath = "$prefix.values.$paramId"
                val param = declaredParams[paramId]
                    ?: return error("E208", "$valuePath: references undeclared parameter '$paramId'.", jsonPath = valuePath)

                when (param.type) {
                    "float" -> {
                        val f = StrictJsonPrimitives.asFiniteFloatOrNull(valueEl)
                            ?: return error("E208", "$valuePath: expected finite number.", jsonPath = valuePath)
                        if (f < param.min || f > param.max) {
                            return error("E208", "$valuePath: $f is outside [${param.min}, ${param.max}].", jsonPath = valuePath)
                        }
                    }
                    "color" -> {
                        val hex = StrictJsonPrimitives.asStringOrNull(valueEl)
                        if (hex == null || !StrictJsonPrimitives.isValidHexColor(hex)) {
                            return error("E208", "$valuePath: expected sRGB hex color '#RRGGBB'.", jsonPath = valuePath)
                        }
                    }
                    "bool" -> {
                        if (StrictJsonPrimitives.asBooleanOrNull(valueEl) == null) {
                            return error("E208", "$valuePath: expected boolean literal.", jsonPath = valuePath)
                        }
                    }
                    "enum" -> {
                        val opt = StrictJsonPrimitives.asStringOrNull(valueEl)
                        if (opt == null || opt !in param.options) {
                            return error("E208", "$valuePath: value is not a declared enum option.", jsonPath = valuePath)
                        }
                    }
                }
            }
        }
        return null
    }

    private fun validatePaths(
        element: JsonElement?,
        availableFiles: Set<String>?,
    ): ImportError? {
        val obj = element as? JsonObject
            ?: return error("E210", "paths: required JSON object for schema 2 manifest.", jsonPath = "paths")

        findUnknownKey(obj, PATHS_KEYS)?.let { key ->
            return error("E202", "paths.$key: unknown key.", jsonPath = "paths.$key")
        }

        val highResult = validatePathEntry(obj, "high", availableFiles)
        if (highResult.error != null) return highResult.error

        val liteResult = validatePathEntry(obj, "lite", availableFiles)
        if (liteResult.error != null) return liteResult.error

        if (highResult.shaderPath == liteResult.shaderPath) {
            return error(
                "E210",
                "paths.lite.shader: must reference a distinct shader file from paths.high.shader.",
                jsonPath = "paths.lite.shader",
            )
        }
        if (availableFiles != null) {
            if ("scene.frag" in availableFiles) {
                return ImportError(
                    code = "E104",
                    stage = Stage.ARCHIVE,
                    message = "Unexpected file 'scene.frag' is not allowed in a schema 2 package.",
                    file = "scene.frag",
                )
            }
            val unexpectedPathFile = availableFiles.firstOrNull {
                it.startsWith("paths/") && it != highResult.shaderPath && it != liteResult.shaderPath
            }
            if (unexpectedPathFile != null) {
                return ImportError(
                    code = "E104",
                    stage = Stage.ARCHIVE,
                    message = "Unexpected path shader '$unexpectedPathFile' is not declared in manifest.json paths.",
                    file = unexpectedPathFile,
                )
            }
        }
        return null
    }

    private data class PathEntryValidation(
        val shaderPath: String? = null,
        val error: ImportError? = null,
    )

    private fun validatePathEntry(
        pathsObj: JsonObject,
        name: String,
        availableFiles: Set<String>?,
    ): PathEntryValidation {
        val pathPrefix = "paths.$name"
        val entryObj = pathsObj[name] as? JsonObject
            ?: return PathEntryValidation(
                error = error("E210", "$pathPrefix: required JSON object.", jsonPath = pathPrefix),
            )

        findUnknownKey(entryObj, PATH_SPEC_KEYS)?.let { key ->
            return PathEntryValidation(
                error = error("E202", "$pathPrefix.$key: unknown key.", jsonPath = "$pathPrefix.$key"),
            )
        }

        val shader = StrictJsonPrimitives.asStringOrNull(entryObj["shader"])
            ?: return PathEntryValidation(
                error = error("E210", "$pathPrefix.shader: required string path.", jsonPath = "$pathPrefix.shader"),
            )
        if (!PATH_SHADER_REGEX.matches(shader)) {
            return PathEntryValidation(
                error = error(
                    "E210",
                    "$pathPrefix.shader: '$shader' must match ^paths/[a-z0-9_-]{1,48}\\.frag$.",
                    jsonPath = "$pathPrefix.shader",
                ),
            )
        }
        if (availableFiles != null && shader !in availableFiles) {
            return PathEntryValidation(
                error = error(
                    "E210",
                    "$pathPrefix.shader: referenced shader '$shader' does not exist in archive.",
                    jsonPath = "$pathPrefix.shader",
                ),
            )
        }
        return PathEntryValidation(shaderPath = shader)
    }

    private fun validateOptionalFloatRange(
        obj: JsonObject,
        key: String,
        min: Float,
        max: Float,
        path: String,
        code: String,
    ): ImportError? {
        val elem = obj[key] ?: return null
        val f = StrictJsonPrimitives.asFiniteFloatOrNull(elem)
            ?: return error(code, "$path: must be a finite number.", jsonPath = path)
        if (f < min || f > max) {
            return error(code, "$path: $f must be in [$min, $max].", jsonPath = path)
        }
        return null
    }

    private fun findUnknownKey(obj: JsonObject, allowed: Set<String>): String? {
        for (key in obj.keys) {
            if (key !in allowed) return key
        }
        return null
    }

    private fun decodeStrictUtf8(bytes: ByteArray): String? {
        return try {
            val decoder = Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            decoder.decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: CharacterCodingException) {
            null
        }
    }

    private fun error(
        code: String,
        message: String,
        jsonPath: String? = null,
        rawLog: String? = null,
    ): ImportError = ImportError(
        code = code,
        stage = Stage.MANIFEST,
        message = message,
        file = "manifest.json",
        rawLog = rawLog,
        jsonPath = jsonPath,
    )

    private fun invalid(
        code: String,
        message: String,
        jsonPath: String? = null,
        rawLog: String? = null,
    ): ManifestValidationResult.Invalid = ManifestValidationResult.Invalid(
        error(code, message, jsonPath, rawLog),
    )
}
