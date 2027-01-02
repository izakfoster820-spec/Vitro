package com.izakfoster.vitro.gl

import com.izakfoster.vitro.pkg.model.RenderPathId

/**
 * Role of the rendering engine producing a health summary.
 * Only [LIVE] engine summaries may drive [AdaptiveController] state.
 */
enum class EngineRole {
    LIVE,
    PREVIEW,
}

/**
 * Process-lifetime key for runtime-induced sticky degradation.
 */
data class RuntimeStickyKey(
    val packageId: String,
    val effectiveTier: TierProfile,
)

/**
 * Stable policy/health context identity separated from transient display refresh rates
 * and per-frame measurement targets.
 *
 * Physical display Hz is intentionally excluded so VRR transitions do not create a new
 * stable context or discard valid health history.
 */
data class AdaptiveContextKey(
    val packageId: String,
    val packageContentHash: String,
    val glVendor: String,
    val glRenderer: String,
    val glVersion: String,
    val effectiveTier: TierProfile,
    val effectiveTierFpsCap: Int,
    val shortEdgePx: Int,
    val longEdgePx: Int,
) {
    init {
        require(packageId.isNotBlank()) { "packageId must not be blank" }
        require(packageContentHash.isNotBlank()) { "packageContentHash must not be blank" }
        require(effectiveTierFpsCap > 0) {
            "effectiveTierFpsCap must be positive, was $effectiveTierFpsCap"
        }
        require(shortEdgePx > 0) { "shortEdgePx must be positive, was $shortEdgePx" }
        require(longEdgePx >= shortEdgePx) {
            "longEdgePx ($longEdgePx) must be >= shortEdgePx ($shortEdgePx)"
        }
    }

    companion object {
        /**
         * Creates an [AdaptiveContextKey] with normalized `(shortEdgePx, longEdgePx)` dimensions.
         */
        fun create(
            packageId: String,
            packageContentHash: String,
            glVendor: String,
            glRenderer: String,
            glVersion: String,
            effectiveTier: TierProfile,
            effectiveTierFpsCap: Int = effectiveTier.fpsCap,
            widthPx: Int,
            heightPx: Int,
        ): AdaptiveContextKey = AdaptiveContextKey(
            packageId = packageId,
            packageContentHash = packageContentHash,
            glVendor = glVendor,
            glRenderer = glRenderer,
            glVersion = glVersion,
            effectiveTier = effectiveTier,
            effectiveTierFpsCap = effectiveTierFpsCap,
            shortEdgePx = minOf(widthPx, heightPx),
            longEdgePx = maxOf(widthPx, heightPx),
        )
    }
}

/**
 * Active Live wallpaper rendering context tracked by [AdaptiveController].
 */
data class ActiveAdaptiveContext(
    val packageId: String,
    val packageContentHash: String,
    val activePath: RenderPathId,
    val effectiveTier: TierProfile,
    val contextKey: AdaptiveContextKey,
) {
    init {
        require(packageId == contextKey.packageId) {
            "packageId '$packageId' must match contextKey.packageId '${contextKey.packageId}'"
        }
        require(packageContentHash == contextKey.packageContentHash) {
            "packageContentHash must match contextKey.packageContentHash"
        }
        require(effectiveTier == contextKey.effectiveTier) {
            "effectiveTier '$effectiveTier' must match contextKey.effectiveTier '${contextKey.effectiveTier}'"
        }
    }
}
