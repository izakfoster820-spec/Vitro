package com.izakfoster.vitro.pkg.model

/**
 * Canonical integer values passed to `uQuality` for shader quality selection.
 */
object SceneQuality {
    const val LITE: Int = 0
    const val STANDARD: Int = 1
    const val HIGH: Int = 2
}

/**
 * Identifier for an internal rendering path resolved by `SelectionPolicy`.
 */
enum class RenderPathId {
    HIGH,
    LITE,
    DEFAULT,
}

/**
 * Defines whether final `uQuality` is owned by the selected path (schema 2)
 * or derived from the effective tier (schema 1 legacy adaptation).
 */
enum class QualityMode {
    TIER_LEGACY,
    PATH_OWNED,
}

/**
 * Single validated shader path within a [MultiPathPackage].
 */
data class RenderPath(
    val id: RenderPathId,
    val shaderPath: String,
    val fragSource: String,
    val qualityMode: QualityMode,
    val defaultSceneQuality: Int,
)

/**
 * Schema-agnostic internal package representation consumed by `SelectionPolicy`.
 *
 * Schema 1 packages are adapted into a single [RenderPathId.DEFAULT] path with
 * [QualityMode.TIER_LEGACY]. Schema 2 packages provide [RenderPathId.HIGH] and
 * [RenderPathId.LITE] with [QualityMode.PATH_OWNED].
 */
data class MultiPathPackage(
    val id: String,
    val paths: Map<RenderPathId, RenderPath>,
    val textures: List<LoadedTexture> = emptyList(),
    val post: PostSpec = PostSpec(),
)
