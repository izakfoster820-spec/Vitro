package com.izakfoster.vitro.signals

import kotlin.math.abs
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
 * - Unfiltered frame-to-frame angular velocity + optional linear acceleration shake drive
 *   for responsive [SpringPhysics] (`uPhysics`) without choking on low-pass filtering or
 *   saturation clamps.
 *
 * Uses primitive fields to avoid per-frame allocations on the render thread.
 */
class MotionFilter {
    private val lock = Any()

    private var hasReference: Boolean = false
    private var hasLatest: Boolean = false
    private var hasPrevStepQuat: Boolean = false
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

    private var prevStepW: Float = 1f
    private var prevStepX: Float = 0f
    private var prevStepY: Float = 0f
    private var prevStepZ: Float = 0f

    private var filteredX: Float = 0f
    private var filteredY: Float = 0f

    private var pendingAccelX: Float = 0f
    private var pendingAccelY: Float = 0f
    private var hasPendingAccel: Boolean = false
    private var smoothedAccelX: Float = 0f
    private var smoothedAccelY: Float = 0f

    private var lastPhysicsDriveX: Float = 0f
    private var lastPhysicsDriveY: Float = 0f

    /**
     * Resets reference quaternion, linear acceleration state, and filtered output so gate
     * re-open produces zero jump.
     */
    fun resetReference() = synchronized(lock) {
        hasReference = false
        hasLatest = false
        hasPrevStepQuat = false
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
        prevStepW = 1f
        prevStepX = 0f
        prevStepY = 0f
        prevStepZ = 0f
        filteredX = 0f
        filteredY = 0f
        pendingAccelX = 0f
        pendingAccelY = 0f
        hasPendingAccel = false
        smoothedAccelX = 0f
        smoothedAccelY = 0f
        lastPhysicsDriveX = 0f
        lastPhysicsDriveY = 0f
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
     * Ingests gravity-free linear acceleration `(ax, ay)` in m/s² from
     * `Sensor.TYPE_LINEAR_ACCELERATION`. Peak-holds the strongest impulse between frames
     * after removing stationary IMU noise floor so brief shakes are never missed at 30-60 Hz.
     */
    fun onLinearAcceleration(ax: Float, ay: Float) = synchronized(lock) {
        if (!ax.isFinite() || !ay.isFinite()) return@synchronized
        val dzX = applyDeadzone(ax, ACCEL_DEADZONE_MPS2)
        val dzY = applyDeadzone(ay, ACCEL_DEADZONE_MPS2)
        if (!hasPendingAccel || abs(dzX) >= abs(pendingAccelX)) {
            pendingAccelX = dzX
        }
        if (!hasPendingAccel || abs(dzY) >= abs(pendingAccelY)) {
            pendingAccelY = dzY
        }
        hasPendingAccel = true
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
     * Reads the most recent unfiltered physics drive `[driveX, driveY]` computed during
     * [update] or [sampleAt] into [out] without allocating.
     */
    fun readLastPhysicsDrive(out: FloatArray) = synchronized(lock) {
        out[0] = lastPhysicsDriveX
        out[1] = lastPhysicsDriveY
    }

    /**
     * Allocation-free per-frame sampler writing `[uGyroX, uGyroY]` into [out].
     */
    fun sampleAt(
        nowNanos: Long,
        sensitivity: Float,
        rotation: DisplayRotation,
        out: FloatArray,
    ) = sampleAt(nowNanos, sensitivity, rotation, out, null)

    /**
     * Allocation-free per-frame sampler writing `[uGyroX, uGyroY]` into [gyroOut] and
     * unfiltered angular-velocity + linear-shake drive `[driveX, driveY]` into [physicsDriveOut].
     */
    fun sampleAt(
        nowNanos: Long,
        sensitivity: Float,
        rotation: DisplayRotation,
        gyroOut: FloatArray,
        physicsDriveOut: FloatArray?,
    ) = synchronized(lock) {
        if (!sensitivity.isFinite() || sensitivity <= 0f) {
            filteredX = 0f
            filteredY = 0f
            lastPhysicsDriveX = 0f
            lastPhysicsDriveY = 0f
            pendingAccelX = 0f
            pendingAccelY = 0f
            hasPendingAccel = false
            smoothedAccelX = 0f
            smoothedAccelY = 0f
            hasLastStepNanos = true
            lastStepNanos = nowNanos
            gyroOut[0] = 0f
            gyroOut[1] = 0f
            if (physicsDriveOut != null) {
                physicsDriveOut[0] = 0f
                physicsDriveOut[1] = 0f
            }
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
        gyroOut[0] = filteredX
        gyroOut[1] = filteredY
        if (physicsDriveOut != null) {
            physicsDriveOut[0] = lastPhysicsDriveX
            physicsDriveOut[1] = lastPhysicsDriveY
        }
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
            lastPhysicsDriveX = 0f
            lastPhysicsDriveY = 0f
            return
        }

        // Update linear acceleration shake drive even if rotation quaternion hasn't arrived yet.
        val accelDriveX: Float
        val accelDriveY: Float
        if (hasPendingAccel) {
            val rawAx = pendingAccelX
            val rawAy = pendingAccelY
            pendingAccelX = 0f
            pendingAccelY = 0f
            hasPendingAccel = false
            val screenAx: Float
            val screenAy: Float
            when (rotation) {
                DisplayRotation.ROTATION_0 -> {
                    screenAx = rawAx
                    screenAy = rawAy
                }
                DisplayRotation.ROTATION_90 -> {
                    screenAx = -rawAy
                    screenAy = rawAx
                }
                DisplayRotation.ROTATION_180 -> {
                    screenAx = -rawAx
                    screenAy = -rawAy
                }
                DisplayRotation.ROTATION_270 -> {
                    screenAx = rawAy
                    screenAy = -rawAx
                }
            }
            smoothedAccelX = screenAx
            smoothedAccelY = screenAy
        } else if (dtSec > 0f) {
            val decay = exp(-dtSec.toDouble() / TAU_ACCEL_DECAY_SEC).toFloat()
            smoothedAccelX *= decay
            smoothedAccelY *= decay
        }
        // Inertial lag opposes device acceleration: accelerating phone right pulls hair left.
        accelDriveX = -smoothedAccelX * LINEAR_ACCEL_DRIVE_SCALE * sensitivity
        accelDriveY = -smoothedAccelY * LINEAR_ACCEL_DRIVE_SCALE * sensitivity

        if (!hasReference || !hasLatest) {
            filteredX = 0f
            filteredY = 0f
            lastPhysicsDriveX = accelDriveX.coerceIn(-MAX_PHYSICS_DRIVE, MAX_PHYSICS_DRIVE)
            lastPhysicsDriveY = accelDriveY.coerceIn(-MAX_PHYSICS_DRIVE, MAX_PHYSICS_DRIVE)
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

        // Compute unfiltered frame-to-frame angular velocity from q_step = q_prev^-1 * q_now
        // so SpringPhysics responds crisply to fast tilts/shakes without 80ms LPF lag or 20° clamp.
        var angVelX = 0f
        var angVelY = 0f
        if (!hasPrevStepQuat) {
            prevStepW = latestW
            prevStepX = latestX
            prevStepY = latestY
            prevStepZ = latestZ
            hasPrevStepQuat = true
        } else if (dtSec > 0f) {
            val pw = prevStepW
            val px = -prevStepX
            val py = -prevStepY
            val pz = -prevStepZ
            var stepW = pw * bw - px * bx - py * by - pz * bz
            var stepX = pw * bx + px * bw + py * bz - pz * by
            var stepY = pw * by - px * bz + py * bw + pz * bx
            var stepZ = pw * bz + px * by - py * bx + pz * bw
            if (stepW < 0f) {
                stepW = -stepW
                stepX = -stepX
                stepY = -stepY
                stepZ = -stepZ
            }
            val stepVLen = sqrt(stepX * stepX + stepY * stepY + stepZ * stepZ)
            val stepScale = if (stepVLen > EPSILON) {
                (2.0 * atan2(stepVLen.toDouble(), stepW.toDouble()) / stepVLen.toDouble()).toFloat()
            } else {
                2f
            }
            val dRotX = stepX * stepScale
            val dRotY = stepY * stepScale
            val dYaw: Float
            val dPitch: Float
            when (rotation) {
                DisplayRotation.ROTATION_0 -> {
                    dYaw = dRotY
                    dPitch = dRotX
                }
                DisplayRotation.ROTATION_90 -> {
                    dYaw = dRotX
                    dPitch = -dRotY
                }
                DisplayRotation.ROTATION_180 -> {
                    dYaw = -dRotY
                    dPitch = -dRotX
                }
                DisplayRotation.ROTATION_270 -> {
                    dYaw = -dRotX
                    dPitch = dRotY
                }
            }
            val invVelDt = 1f / dtSec.coerceAtLeast(MIN_VEL_DT_SEC)
            angVelX = ((dYaw / maxAngleRad) * invVelDt).coerceIn(-MAX_PHYSICS_DRIVE, MAX_PHYSICS_DRIVE)
            angVelY = ((dPitch / maxAngleRad) * invVelDt).coerceIn(-MAX_PHYSICS_DRIVE, MAX_PHYSICS_DRIVE)
            prevStepW = latestW
            prevStepX = latestX
            prevStepY = latestY
            prevStepZ = latestZ
        }

        lastPhysicsDriveX = (angVelX + accelDriveX).coerceIn(-MAX_PHYSICS_DRIVE, MAX_PHYSICS_DRIVE)
        lastPhysicsDriveY = (angVelY + accelDriveY).coerceIn(-MAX_PHYSICS_DRIVE, MAX_PHYSICS_DRIVE)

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

    private fun applyDeadzone(value: Float, deadzone: Float): Float {
        return when {
            value > deadzone -> value - deadzone
            value < -deadzone -> value + deadzone
            else -> 0f
        }
    }

    companion object {
        const val TAU_LOWPASS_SEC: Double = 0.080
        const val TAU_RECENTER_SEC: Double = 3.0
        const val BASE_MAX_ANGLE_DEG: Double = 20.0
        const val ACCEL_DEADZONE_MPS2: Float = 0.35f
        const val LINEAR_ACCEL_DRIVE_SCALE: Float = 0.65f
        const val MAX_PHYSICS_DRIVE: Float = 14.0f
        private const val TAU_ACCEL_DECAY_SEC: Double = 0.055
        private const val MIN_VEL_DT_SEC: Float = 1e-3f
        private const val MAX_DT_SEC: Double = 0.25
        private const val NANOS_PER_SEC: Double = 1_000_000_000.0
        private const val EPSILON: Float = 1e-6f
        private const val SLERP_NLERP_THRESHOLD: Float = 0.9995f
    }
}
