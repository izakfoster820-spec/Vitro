package com.izakfoster.vitro.pkg.model

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonClassDiscriminator
import kotlinx.serialization.json.JsonElement
import java.io.File

/**
 * Strict schema-1 and minimal schema-2 `.vtr` package manifest model (§2.2, Stage 2.4).
 */
@Serializable
data class PathSpec(
    val shader: String,
)

@Serializable
data class ManifestPaths(
    val high: PathSpec,
    val lite: PathSpec,
)

@Serializable
data class Manifest(
    val schema: Int,
    val id: String,
    val name: String,
    val version: String,
    val author: String? = null,
    val description: String? = null,
    val license: String? = null,
    val post: PostSpec = PostSpec(),
    val textures: List<TextureSpec> = emptyList(),
    val params: List<ParamSpec> = emptyList(),
    val presets: List<BuiltInPreset> = emptyList(),
    val paths: ManifestPaths? = null,
)

@OptIn(ExperimentalSerializationApi::class)
@Serializable
@JsonClassDiscriminator("type")
sealed interface ParamSpec {
    val id: String
    val label: String
    val group: String?

    @Serializable
    @SerialName("float")
    data class FloatParam(
        override val id: String,
        override val label: String,
        override val group: String? = null,
        val default: Float,
        val min: Float,
        val max: Float,
        val step: Float? = null,
    ) : ParamSpec

    @Serializable
    @SerialName("color")
    data class ColorParam(
        override val id: String,
        override val label: String,
        override val group: String? = null,
        val default: String,
    ) : ParamSpec

    @Serializable
    @SerialName("bool")
    data class BoolParam(
        override val id: String,
        override val label: String,
        override val group: String? = null,
        val default: Boolean,
    ) : ParamSpec

    @Serializable
    @SerialName("enum")
    data class EnumParam(
        override val id: String,
        override val label: String,
        override val group: String? = null,
        val default: String,
        val options: List<String>,
    ) : ParamSpec
}

@Serializable
data class BuiltInPreset(
    val name: String,
    val values: Map<String, JsonElement> = emptyMap(),
)

/**
 * Post-processing overrides carried by user presets and `active.json` (§2.7, §5.2).
 */
@Serializable
data class PostOverrides(
    val exposure: Float? = null,
    val bloomIntensity: Float? = null,
    val bloomThreshold: Float? = null,
)

/**
 * Importer crash sentinel written to `state/validating.json` before GL validation (§2.5).
 */
@Serializable
data class ValidatorSentinel(
    val id: String,
    val sha256: String,
)

/**
 * Persistent record of archive SHA-256 hashes that crashed the GPU driver during validation (E701).
 */
@Serializable
data class CrashedHashes(
    val hashes: Set<String> = emptySet(),
)

/**
 * Metadata for a validated package installed under `filesDir/packages/<id>/`.
 */
data class InstalledPackage(
    val id: String,
    val manifest: Manifest,
    val directory: File,
    val previewFile: File?,
    val sizeBytes: Long,
)
