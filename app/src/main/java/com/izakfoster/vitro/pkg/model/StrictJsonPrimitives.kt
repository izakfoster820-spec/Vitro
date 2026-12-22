package com.izakfoster.vitro.pkg.model

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive

/**
 * Strict JSON primitive parsers shared by `ManifestValidator` and `ValueResolver`.
 *
 * Unlike `kotlinx.serialization`'s default primitive coercions, these enforce exact JSON
 * token types (e.g., `"true"` is rejected for `bool`, `"1.5"` is rejected for `float`,
 * integer literals like `1` are accepted for `float`, and `NaN`/`Infinity`/overflowing
 * floats are rejected).
 */
object StrictJsonPrimitives {
    private val INTEGER_REGEX = Regex("^-?(?:0|[1-9][0-9]*)$")
    val HEX_COLOR_REGEX: Regex = Regex("^#[0-9A-Fa-f]{6}$")

    fun asStringOrNull(element: JsonElement?): String? {
        val prim = element as? JsonPrimitive ?: return null
        if (prim is JsonNull || !prim.isString) return null
        return prim.content
    }

    fun asBooleanOrNull(element: JsonElement?): Boolean? {
        val prim = element as? JsonPrimitive ?: return null
        if (prim is JsonNull || prim.isString) return null
        return when (prim.content) {
            "true" -> true
            "false" -> false
            else -> null
        }
    }

    fun asIntOrNull(element: JsonElement?): Int? {
        val prim = element as? JsonPrimitive ?: return null
        if (prim is JsonNull || prim.isString) return null
        if (!INTEGER_REGEX.matches(prim.content)) return null
        return prim.content.toIntOrNull()
    }

    /**
     * Parses a JSON number literal (including integer literals like `1`) into a finite [Float].
     * Rejects strings, booleans, `null`, `NaN`, `Infinity`, and numbers that overflow Float32.
     */
    fun asFiniteFloatOrNull(element: JsonElement?): Float? {
        val prim = element as? JsonPrimitive ?: return null
        if (prim is JsonNull || prim.isString) return null
        val content = prim.content
        if (content == "true" || content == "false") return null
        val asDouble = content.toDoubleOrNull() ?: return null
        if (!asDouble.isFinite()) return null
        val asFloat = asDouble.toFloat()
        if (!asFloat.isFinite()) return null
        return asFloat
    }

    fun isValidHexColor(value: String): Boolean = HEX_COLOR_REGEX.matches(value)
}
