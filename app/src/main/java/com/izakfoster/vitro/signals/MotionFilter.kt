package com.izakfoster.vitro.signals

import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt

enum class DisplayRotation(val degrees: Int) {
    ROTATION_0(0),
    ROTATION_90(90),
    ROTATION_180(180),
    ROTATION_270(270),
    ;

    companion object {
        fun fromSurfaceRotation(surfaceRotation: Int): DisplayRotation = when (surfaceRotation) {
            1 -> ROTATION_90
            2 -> ROTATION_180
            3 -> ROTATION_270
            else -> ROTATION_0
        }
    }
}

/**
 * Pure JVM quaternion tilt filter implementing Blueprint §4.2:
 * - Relative rotation `q_rel = q_ref^-1 * q_now`
 * - Display rotation remap for 0°/90°/180°/270°
 * - Sensitivity scaling (`maxAngle = 20° / sensitivity`), clamped to `[-1, 1]`
 * - Exponential low-pass filter (`τ = 80 ms`)
 * - Shortest-arc spherical auto-recentering (`τ = 3.0 s`)
 *
 * Uses primitive fields to avoid per-frame allocations on the render thread.
 */
class MotionFilter {
    private val lock = Any()

    private var hasReference: Boolean = false
    private var hasLatest: Boolean = false
    private var hasLastStepNanos: Boolean = false
    private var lastStepNanos: Long = 0L

    private var refW: Float = 1f
    private var refX: Float = 0f
    private var refY: Float = 0f
    private var refZ: Float = 0f

    private var latestW: Float = 1f
    private var latestX: Float = 0f
    private var latestY: Float = 0f
    private var latestZ: Float = 0f

    private var filteredX: Float = 0f
    private var filteredY: Float = 0f

    /**
     * Resets reference quaternion and filtered output so gate re-open produces zero jump.
     */
    fun resetReference() = synchronized(lock) {
        hasReference = false
        hasLatest = false
        hasLastStepNanos = false
        lastStepNanos = 0L
        refW = 1f
        refX = 0f
        refY = 0f
        refZ = 0f
        latestW = 1f
        latestX = 0f
        latestY = 0f
        latestZ = 0f
        filteredX = 0f
        filteredY = 0f
    }

    /**
     * Ingests a raw device quaternion `(w, x, y, z)` from a sensor callback.
     */
    fun onSensorQuaternion(w: Float, x: Float, y: Float, z: Float) = synchronized(lock) {
        setLatestNormalizedLocked(w, x, y, z)
        if (!hasReference) {
            refW = latestW
            refX = latestX
            refY = latestY
            refZ = latestZ
            hasReference = true
        }
    }

    /**
     * Deterministic test entry point combining quaternion ingest and fixed-timestep advance.
     */
    fun update(
        w: Float,
        x: Float,
        y: Float,
        z: Float,
        dtSec: Float,
        sensitivity: Float = 1f,
        rotation: DisplayRotation = DisplayRotation.ROTATION_0,
    ): Pair<Float, Float> = synchronized(lock) {
        onSensorQuaternionLocked(w, x, y, z)
        val clampedDt = if (dtSec.isFinite()) dtSec.coerceAtLeast(0f) else 0f
        stepLocked(clampedDt, sensitivity, rotation)
        filteredX to filteredY
    }

    /**
     * Allocation-free per-frame sampler writing `[uGyroX, uGyroY]` into [out].
     */
    fun sampleAt(
        nowNanos: Long,
        sensitivity: Float,
        rotation: DisplayRotation,
        out: FloatArray,
    ) = synchronized(lock) {
        if (!sensitivity.isFinite() || sensitivity <= 0f) {
            filteredX = 0f
            filteredY = 0f
            hasLastStepNanos = true
            lastStepNanos = nowNanos
            out[0] = 0f
            out[1] = 0f
            return@synchronized
        }
        val dtSec = if (hasLastStepNanos) {
            ((nowNanos - lastStepNanos) / NANOS_PER_SEC).coerceIn(0.0, MAX_DT_SEC).toFloat()
        } else {
            0f
        }
        hasLastStepNanos = true
        lastStepNanos = nowNanos
        stepLocked(dtSec, sensitivity, rotation)
        out[0] = filteredX
        out[1] = filteredY
    }

    private fun onSensorQuaternionLocked(w: Float, x: Float, y: Float, z: Float) {
        setLatestNormalizedLocked(w, x, y, z)
        if (!hasReference) {
            refW = latestW
            refX = latestX
            refY = latestY
            refZ = latestZ
            hasReference = true
        }
    }

    private fun stepLocked(dtSec: Float, sensitivity: Float, rotation: DisplayRotation) {
        if (!sensitivity.isFinite() || sensitivity <= 0f) {
            filteredX = 0f
            filteredY = 0f
            return
        }
        if (!hasReference || !hasLatest) {
            filteredX = 0f
            filteredY = 0f
            return
        }

        // q_rel = q_ref^-1 * q_now (unit quaternion inverse is conjugate).
        val aw = refW
        val ax = -refX
        val ay = -refY
        val az = -refZ

        val bw = latestW
        val bx = latestX
        val by = latestY
        val bz = latestZ

        var relW = aw * bw - ax * bx - ay * by - az * bz
        var relX = aw * bx + ax * bw + ay * bz - az * by
        var relY = aw * by - ax * bz + ay * bw + az * bx
        var relZ = aw * bz + ax * by - ay * bx + az * bw

        // Keep angle within [0, pi] by selecting the positive-w hemisphere.
        if (relW < 0f) {
            relW = -relW
            relX = -relX
            relY = -relY
            relZ = -relZ
        }

        val vLen = sqrt(relX * relX + relY * relY + relZ * relZ)
        val scale = if (vLen > EPSILON) {
            (2.0 * atan2(vLen.toDouble(), relW.toDouble()) / vLen.toDouble()).toFloat()
        } else {
            2f
        }
        val rotX = relX * scale
        val rotY = relY * scale

        val screenYaw: Float
        val screenPitch: Float
        when (rotation) {
            DisplayRotation.ROTATION_0 -> {
                screenYaw = rotY
                screenPitch = rotX
            }
            DisplayRotation.ROTATION_90 -> {
                screenYaw = rotX
                screenPitch = -rotY
            }
            DisplayRotation.ROTATION_180 -> {
                screenYaw = -rotY
                screenPitch = -rotX
            }
            DisplayRotation.ROTATION_270 -> {
                screenYaw = -rotX
                screenPitch = rotY
            }
        }

        val maxAngleRad = Math.toRadians(BASE_MAX_ANGLE_DEG / sensitivity.toDouble()).toFloat()
        val targetX = (screenYaw / maxAngleRad).coerceIn(-1f, 1f)
        val targetY = (screenPitch / maxAngleRad).coerceIn(-1f, 1f)

        if (dtSec > 0f) {
            val alphaLp = (1.0 - exp(-dtSec.toDouble() / TAU_LOWPASS_SEC)).toFloat()
            filteredX += (targetX - filteredX) * alphaLp
            filteredY += (targetY - filteredY) * alphaLp

            val alphaRef = (1.0 - exp(-dtSec.toDouble() / TAU_RECENTER_SEC)).toFloat()
            if (alphaRef > 0f) {
                slerpRefTowardLatestLocked(alphaRef)
            }
        }
    }

    private fun slerpRefTowardLatestLocked(t: Float) {
        var bw = latestW
        var bx = latestX
        var by = latestY
        var bz = latestZ

        var dot = refW * bw + refX * bx + refY * by + refZ * bz
        // Shortest-arc guardrail: flip target hemisphere if dot < 0 to prevent 360° spin.
        if (dot < 0f) {
            bw = -bw
            bx = -bx
            by = -by
            bz = -bz
            dot = -dot
        }
        dot = dot.coerceIn(0f, 1f)

        val outW: Float
        val outX: Float
        val outY: Float
        val outZ: Float
        if (dot > SLERP_NLERP_THRESHOLD) {
            val s0 = 1f - t
            outW = s0 * refW + t * bw
            outX = s0 * refX + t * bx
            outY = s0 * refY + t * by
            outZ = s0 * refZ + t * bz
        } else {
            val theta0 = acos(dot.toDouble())
            val sinTheta0 = sin(theta0)
            val theta = theta0 * t.toDouble()
            val sinTheta = sin(theta)
            val s0 = (cos(theta) - dot.toDouble() * sinTheta / sinTheta0).toFloat()
            val s1 = (sinTheta / sinTheta0).toFloat()
            outW = s0 * refW + s1 * bw
            outX = s0 * refX + s1 * bx
            outY = s0 * refY + s1 * by
            outZ = s0 * refZ + s1 * bz
        }

        val norm = sqrt(outW * outW + outX * outX + outY * outY + outZ * outZ)
        if (norm > EPSILON && norm.isFinite()) {
            val inv = 1f / norm
            refW = outW * inv
            refX = outX * inv
            refY = outY * inv
            refZ = outZ * inv
        } else {
            refW = 1f
            refX = 0f
            refY = 0f
            refZ = 0f
        }
    }

    private fun setLatestNormalizedLocked(w: Float, x: Float, y: Float, z: Float) {
        if (!w.isFinite() || !x.isFinite() || !y.isFinite() || !z.isFinite()) {
            return
        }
        val norm = sqrt(w * w + x * x + y * y + z * z)
        if (norm > EPSILON && norm.isFinite()) {
            val inv = 1f / norm
            latestW = w * inv
            latestX = x * inv
            latestY = y * inv
            latestZ = z * inv
        } else {
            latestW = 1f
            latestX = 0f
            latestY = 0f
            latestZ = 0f
        }
        hasLatest = true
    }

    companion object {
        const val TAU_LOWPASS_SEC: Double = 0.080
        const val TAU_RECENTER_SEC: Double = 3.0
        const val BASE_MAX_ANGLE_DEG: Double = 20.0
        private const val MAX_DT_SEC: Double = 0.25
        private const val NANOS_PER_SEC: Double = 1_000_000_000.0
        private const val EPSILON: Float = 1e-6f
        private const val SLERP_NLERP_THRESHOLD: Float = 0.9995f
    }
}
