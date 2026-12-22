package com.izakfoster.vitro.gl

import kotlin.math.ceil
import kotlin.math.roundToInt

data class SizePx(val width: Int, val height: Int)

/**
 * Performance tier table (§3.4):
 * - BATTERY:  0.55x scale, 30 FPS cap, 3 bloom levels (5 Dual-Kawase passes), uQuality = 0
 * - BALANCED: 0.75x scale, 60 FPS cap, 5 bloom levels (9 Dual-Kawase passes), uQuality = 1
 * - ULTRA:    1.00x scale, 60 FPS cap, 6 bloom levels (11 Dual-Kawase passes), uQuality = 2
 */
enum class TierProfile(
    val sceneScale: Float,
    val fpsCap: Int,
    val bloomLevels: Int,
    val uQuality: Int,
) {
    BATTERY(sceneScale = 0.55f, fpsCap = 30, bloomLevels = 3, uQuality = 0),
    BALANCED(sceneScale = 0.75f, fpsCap = 60, bloomLevels = 5, uQuality = 1),
    ULTRA(sceneScale = 1.00f, fpsCap = 60, bloomLevels = 6, uQuality = 2),
    ;

    val bloomDownPasses: Int
        get() = bloomLevels

    val bloomUpPasses: Int
        get() = bloomLevels - 1

    val totalBloomPasses: Int
        get() = bloomLevels * 2 - 1

    /**
     * Computes the tier-scaled scene FBO size with the short edge capped at 1440 px (§3.4 / B8).
     */
    fun sceneSize(surfaceWidth: Int, surfaceHeight: Int): SizePx {
        val safeW = surfaceWidth.coerceAtLeast(1)
        val safeH = surfaceHeight.coerceAtLeast(1)
        var scaledW = (safeW * sceneScale).roundToInt().coerceAtLeast(1)
        var scaledH = (safeH * sceneScale).roundToInt().coerceAtLeast(1)
        val shortEdge = minOf(scaledW, scaledH)
        if (shortEdge > MAX_SCENE_SHORT_EDGE_PX) {
            val capScale = MAX_SCENE_SHORT_EDGE_PX.toFloat() / shortEdge.toFloat()
            scaledW = (scaledW * capScale).roundToInt().coerceAtLeast(1)
            scaledH = (scaledH * capScale).roundToInt().coerceAtLeast(1)
        }
        return SizePx(scaledW, scaledH)
    }

    /**
     * Computes Dual-Kawase mip dimensions starting at half scene resolution using
     * `max(1, prevSize / 2)` so odd-sized and NPOT surfaces stay exact across tier switches.
     */
    fun bloomMipSizes(sceneWidth: Int, sceneHeight: Int): List<SizePx> {
        var w = sceneWidth.coerceAtLeast(1)
        var h = sceneHeight.coerceAtLeast(1)
        return List(bloomLevels) {
            w = maxOf(1, w / 2)
            h = maxOf(1, h / 2)
            SizePx(w, h)
        }
    }

    companion object {
        const val MAX_SCENE_SHORT_EDGE_PX: Int = 1440
        private const val REFRESH_EPSILON_HZ: Float = 0.25f

        /**
         * Smallest integer divisor `n >= 1` such that `displayHz / n <= cap` (with a small
         * tolerance for hardware panels reporting e.g. 60.000004 Hz).
         */
        fun frameDivisor(displayHz: Float, cap: Int): Int {
            if (displayHz <= 0f || cap <= 0) return 1
            val limit = cap.toFloat() + REFRESH_EPSILON_HZ
            if (displayHz <= limit) return 1
            return ceil(displayHz / limit).toInt().coerceAtLeast(1)
        }

        /**
         * Effective FPS via integer divisor pacing (§3.4 / B3): largest `displayHz / n <= cap`.
         */
        fun effectiveFps(displayHz: Float, cap: Int): Float {
            if (displayHz <= 0f) return cap.coerceAtLeast(1).toFloat()
            return displayHz / frameDivisor(displayHz, cap)
        }
    }
}
