package com.izakfoster.vitro.signals

import kotlin.math.abs

/**
 * Zero-allocation CPU-side 2D spring-damper simulation driving `uniform vec2 uPhysics`.
 *
 * Driven by unfiltered angular velocity + optional linear-acceleration shake impulse
 * (or legacy `deltaGyro / dt` via [step]/[sampleAt]), tuned slightly overdamped
 * (`zeta = 1.05`) for natural weighted settling without rubbery bounce, and clamped
 * strictly to `[-1.0, 1.0]`.
 *
 * Uses only primitive fields and writes results into the caller's [FloatArray] buffer.
 */
class SpringPhysics {
    private var posX: Float = 0f
    private var posY: Float = 0f
    private var velX: Float = 0f
    private var velY: Float = 0f
    private var prevGyroX: Float = 0f
    private var prevGyroY: Float = 0f
    private var hasPrev: Boolean = false
    private var lastNanos: Long = 0L

    fun reset() {
        posX = 0f
        posY = 0f
        velX = 0f
        velY = 0f
        prevGyroX = 0f
        prevGyroY = 0f
        hasPrev = false
        lastNanos = 0L
    }

    /**
     * Allocation-free per-frame sampler computing `dt` from [nowNanos] and writing
     * `[physicsX, physicsY]` into [out] using `(gyro - prevGyro) / dt`.
     */
    fun sampleAt(nowNanos: Long, gyroX: Float, gyroY: Float, out: FloatArray) {
        val dtSec = if (lastNanos != 0L) {
            ((nowNanos - lastNanos) / NANOS_PER_SEC).toFloat()
        } else {
            0f
        }
        lastNanos = nowNanos
        step(gyroX, gyroY, dtSec, out)
    }

    /**
     * Allocation-free per-frame sampler computing `dt` from [nowNanos] and driving the spring
     * directly from unfiltered angular velocity + linear acceleration shake impulse `[driveX, driveY]`.
     */
    fun sampleDriveAt(nowNanos: Long, driveX: Float, driveY: Float, out: FloatArray) {
        val dtSec = if (lastNanos != 0L) {
            ((nowNanos - lastNanos) / NANOS_PER_SEC).toFloat()
        } else {
            0f
        }
        lastNanos = nowNanos
        stepDrive(driveX, driveY, dtSec, out)
    }

    /**
     * Advances the spring-damper simulation by [dtSec] seconds using gyroscope velocity
     * derived from `(gyro - prevGyro) / dt`, writing `[physicsX, physicsY]` into [out].
     */
    fun step(gyroX: Float, gyroY: Float, dtSec: Float, out: FloatArray) {
        val safeGyroX = if (gyroX.isFinite()) gyroX else 0f
        val safeGyroY = if (gyroY.isFinite()) gyroY else 0f

        if (!hasPrev) {
            prevGyroX = safeGyroX
            prevGyroY = safeGyroY
            hasPrev = true
            out[0] = 0f
            out[1] = 0f
            return
        }

        if (!dtSec.isFinite() || dtSec <= 0f) {
            out[0] = posX
            out[1] = posY
            return
        }

        val velDt = dtSec.coerceAtLeast(MIN_DT_SEC)
        val gvx = ((safeGyroX - prevGyroX) / velDt).coerceIn(-MAX_GYRO_VEL, MAX_GYRO_VEL)
        val gvy = ((safeGyroY - prevGyroY) / velDt).coerceIn(-MAX_GYRO_VEL, MAX_GYRO_VEL)
        prevGyroX = safeGyroX
        prevGyroY = safeGyroY

        stepDrive(gvx, gvy, dtSec, out)
    }

    /**
     * Advances the spring-damper simulation by [dtSec] seconds using a direct drive force
     * `[driveX, driveY]` (angular velocity + linear shake impulse), writing `[physicsX, physicsY]`
     * into [out].
     */
    fun stepDrive(driveX: Float, driveY: Float, dtSec: Float, out: FloatArray) {
        val safeDriveX = if (driveX.isFinite()) driveX.coerceIn(-MAX_GYRO_VEL, MAX_GYRO_VEL) else 0f
        val safeDriveY = if (driveY.isFinite()) driveY.coerceIn(-MAX_GYRO_VEL, MAX_GYRO_VEL) else 0f

        if (!dtSec.isFinite() || dtSec <= 0f) {
            out[0] = posX
            out[1] = posY
            return
        }

        var remaining = dtSec.coerceAtMost(MAX_DT_SEC)
        while (remaining > 0f) {
            val h = if (remaining > MAX_SUBSTEP_SEC) MAX_SUBSTEP_SEC else remaining
            val ax = DRIVE_GAIN * safeDriveX - STIFFNESS_K * posX - DAMPING_C * velX
            val ay = DRIVE_GAIN * safeDriveY - STIFFNESS_K * posY - DAMPING_C * velY
            velX += ax * h
            velY += ay * h
            posX += velX * h
            posY += velY * h

            if (posX >= 1f) {
                posX = 1f
                if (velX > 0f) velX = 0f
            } else if (posX <= -1f) {
                posX = -1f
                if (velX < 0f) velX = 0f
            }
            if (posY >= 1f) {
                posY = 1f
                if (velY > 0f) velY = 0f
            } else if (posY <= -1f) {
                posY = -1f
                if (velY < 0f) velY = 0f
            }

            remaining -= h
        }

        if (abs(posX) < REST_EPSILON && abs(velX) < REST_EPSILON) {
            posX = 0f
            velX = 0f
        }
        if (abs(posY) < REST_EPSILON && abs(velY) < REST_EPSILON) {
            posY = 0f
            velY = 0f
        }

        out[0] = posX
        out[1] = posY
    }

    companion object {
        const val STIFFNESS_K: Float = 36.0f
        const val DAMPING_C: Float = 12.6f
        const val DRIVE_GAIN: Float = 18.0f
        const val MAX_DT_SEC: Float = 0.10f
        const val MIN_DT_SEC: Float = 1e-4f
        const val MAX_SUBSTEP_SEC: Float = 1f / 120f
        const val MAX_GYRO_VEL: Float = 14.0f
        private const val REST_EPSILON: Float = 1e-6f
        private const val NANOS_PER_SEC: Double = 1_000_000_000.0
    }
}
