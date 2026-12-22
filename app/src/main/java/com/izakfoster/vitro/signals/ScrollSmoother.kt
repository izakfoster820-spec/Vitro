package com.izakfoster.vitro.signals

import kotlin.math.abs
import kotlin.math.exp

/**
 * Pure JVM critically damped spring smoother for launcher horizontal scroll offset (§4.2).
 *
 * Remains pinned to neutral `0.5f` until the launcher proves it reports real changing offsets
 * (`xOffsetStep > 0f` and an observed delta greater than [OFFSET_CHANGE_EPSILON]).
 */
class ScrollSmoother {
    private val lock = Any()

    private var position: Float = NEUTRAL
    private var velocity: Float = 0f
    private var rawTarget: Float = NEUTRAL

    private var hasFirstValidOffset: Boolean = false
    private var firstValidOffset: Float = NEUTRAL
    private var launcherProven: Boolean = false

    private var hasLastSampleNanos: Boolean = false
    private var lastSampleNanos: Long = 0L

    fun onOffset(xOffset: Float, xOffsetStep: Float) = synchronized(lock) {
        if (!xOffset.isFinite()) return@synchronized
        val stepValid = xOffsetStep.isFinite() && xOffsetStep > 0f
        if (!stepValid) return@synchronized

        val clamped = xOffset.coerceIn(0f, 1f)
        if (!hasFirstValidOffset) {
            hasFirstValidOffset = true
            firstValidOffset = clamped
        } else if (!launcherProven && abs(clamped - firstValidOffset) > OFFSET_CHANGE_EPSILON) {
            launcherProven = true
        }

        if (launcherProven) {
            rawTarget = clamped
        }
    }

    fun step(dtSec: Float, enabled: Boolean = true): Float = synchronized(lock) {
        if (!enabled) {
            position = NEUTRAL
            velocity = 0f
            return@synchronized NEUTRAL
        }

        val target = if (launcherProven) rawTarget else NEUTRAL
        val dt = if (dtSec.isFinite()) dtSec.coerceIn(0f, MAX_DT_SEC) else 0f
        if (dt > 0f) {
            // Exact analytical critically damped spring solution (no overshoot).
            val x0 = position - target
            val v0 = velocity
            val e = exp((-OMEGA * dt).toDouble()).toFloat()
            val c2 = v0 + OMEGA * x0
            position = (target + (x0 + c2 * dt) * e).coerceIn(0f, 1f)
            velocity = (v0 - OMEGA * c2 * dt) * e
        }
        position
    }

    fun sampleAt(nowNanos: Long, enabled: Boolean = true): Float = synchronized(lock) {
        val dtSec = if (hasLastSampleNanos) {
            ((nowNanos - lastSampleNanos) / NANOS_PER_SEC).coerceIn(0.0, MAX_DT_SEC.toDouble()).toFloat()
        } else {
            0f
        }
        hasLastSampleNanos = true
        lastSampleNanos = nowNanos
        stepLocked(dtSec, enabled)
    }

    fun resetClock() = synchronized(lock) {
        hasLastSampleNanos = false
        lastSampleNanos = 0L
    }

    fun isLauncherProven(): Boolean = synchronized(lock) {
        launcherProven
    }

    private fun stepLocked(dtSec: Float, enabled: Boolean): Float {
        if (!enabled) {
            position = NEUTRAL
            velocity = 0f
            return NEUTRAL
        }
        val target = if (launcherProven) rawTarget else NEUTRAL
        val dt = if (dtSec.isFinite()) dtSec.coerceIn(0f, MAX_DT_SEC) else 0f
        if (dt > 0f) {
            val x0 = position - target
            val v0 = velocity
            val e = exp((-OMEGA * dt).toDouble()).toFloat()
            val c2 = v0 + OMEGA * x0
            position = (target + (x0 + c2 * dt) * e).coerceIn(0f, 1f)
            velocity = (v0 - OMEGA * c2 * dt) * e
        }
        return position
    }

    companion object {
        const val NEUTRAL: Float = 0.5f
        const val TAU_SEC: Float = 0.120f
        const val OFFSET_CHANGE_EPSILON: Float = 1e-4f
        private const val OMEGA: Float = 1f / TAU_SEC
        private const val MAX_DT_SEC: Float = 0.25f
        private const val NANOS_PER_SEC: Double = 1_000_000_000.0
    }
}
