package com.izakfoster.vitro.gl

import com.izakfoster.vitro.pkg.model.LoadedPackage
import com.izakfoster.vitro.pkg.model.PostSpec
import com.izakfoster.vitro.pkg.model.RenderPathId
import kotlin.math.roundToInt

/**
 * Pure JVM resource and performance ceilings owned by a [TierProfile].
 *
 * Separate from path-owned scene complexity (`sceneQuality`), ensuring Tier ceilings
 * control FPS, render resolution, and Bloom mip depth without double-degrading schema 2 paths.
 */
data class RenderCeilings(
    val fpsCap: Int,
    val renderScale: Float,
    val bloomLevels: Int,
    val maxSceneShortEdgePx: Int = TierProfile.MAX_SCENE_SHORT_EDGE_PX,
) {
    init {
        require(fpsCap > 0) { "fpsCap must be positive, was $fpsCap" }
        require(renderScale.isFinite() && renderScale > 0f && renderScale <= 1.0f) {
            "renderScale must be finite in (0.0, 1.0], was $renderScale"
        }
        require(bloomLevels >= 0) { "bloomLevels must be non-negative, was $bloomLevels" }
        require(maxSceneShortEdgePx > 0) {
            "maxSceneShortEdgePx must be positive, was $maxSceneShortEdgePx"
        }
    }

    /**
     * Computes the scaled scene FBO size with the short edge capped at [maxSceneShortEdgePx].
     */
    fun sceneSize(surfaceWidth: Int, surfaceHeight: Int): SizePx {
        val safeW = surfaceWidth.coerceAtLeast(1)
        val safeH = surfaceHeight.coerceAtLeast(1)
        var scaledW = (safeW * renderScale).roundToInt().coerceAtLeast(1)
        var scaledH = (safeH * renderScale).roundToInt().coerceAtLeast(1)
        val shortEdge = minOf(scaledW, scaledH)
        if (shortEdge > maxSceneShortEdgePx) {
            val capScale = maxSceneShortEdgePx.toFloat() / shortEdge.toFloat()
            scaledW = (scaledW * capScale).roundToInt().coerceAtLeast(1)
            scaledH = (scaledH * capScale).roundToInt().coerceAtLeast(1)
        }
        return SizePx(scaledW, scaledH)
    }

    /**
     * Computes Dual-Kawase mip dimensions starting at half scene resolution using
     * `max(1, prevSize / 2)` (empty when [bloomLevels] is 0).
     */
    fun bloomMipSizes(sceneWidth: Int, sceneHeight: Int): List<SizePx> {
        if (bloomLevels == 0) return emptyList()
        var w = sceneWidth.coerceAtLeast(1)
        var h = sceneHeight.coerceAtLeast(1)
        return List(bloomLevels) {
            w = maxOf(1, w / 2)
            h = maxOf(1, h / 2)
            SizePx(w, h)
        }
    }

    companion object {
        fun fromTier(tier: TierProfile): RenderCeilings = RenderCeilings(
            fpsCap = tier.fpsCap,
            renderScale = tier.sceneScale,
            bloomLevels = tier.bloomLevels,
            maxSceneShortEdgePx = TierProfile.MAX_SCENE_SHORT_EDGE_PX,
        )
    }
}

/**
 * Reason why [SelectionPolicy] adjusted the requested Tier or Path.
 */
enum class SelectionOverrideReason {
    TECHNICAL_SAFETY,
    THERMAL_SEVERE,
    AUTO_BATTERY_TIER_CAP,
    THERMAL_MODERATE_ADAPTIVE,
    RUNTIME_HEALTH_ADAPTIVE,
    CONSTRAINED_DEVICE,
    REQUESTED_PATH_UNAVAILABLE,
}

/**
 * Immutable resolved rendering contract produced by [SelectionPolicy] and consumed by `Renderer`.
 *
 * Contains no package schema metadata; `Renderer` executes these fields directly.
 */
data class ResolvedRenderConfig(
    val packageId: String,
    val selectedPath: RenderPathId,
    val effectiveTier: TierProfile,
    val ceilings: RenderCeilings,
    val sceneQuality: Int,
    val loadedPackage: LoadedPackage,
    val overrideReason: SelectionOverrideReason? = null,
)

/**
 * Pure JVM snapshot of the frame parameters derived by `Renderer` from a [ResolvedRenderConfig].
 */
data class ResolvedFramePlan(
    val packageId: String,
    val fragSource: String,
    val sceneSize: SizePx,
    val bloomMipSizes: List<SizePx>,
    val fpsCap: Int,
    val sceneQuality: Int,
    val post: PostSpec,
)
