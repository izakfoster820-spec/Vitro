package com.izakfoster.vitro.core

import kotlinx.serialization.json.Json

/**
 * Shared strict `kotlinx.serialization` JSON configuration (§1.3, §2.2, Guardrail #4).
 */
object VitroJson {
    val strict: Json = Json {
        ignoreUnknownKeys = false
        isLenient = false
        coerceInputValues = false
        allowSpecialFloatingPointValues = false
        encodeDefaults = true
    }
}
