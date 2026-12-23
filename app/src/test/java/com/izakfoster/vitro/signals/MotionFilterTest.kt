package com.izakfoster.vitro.signals

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

class MotionFilterTest {

    private fun axisAngleQuat(ax: Double, ay: Double, az: Double, deg: Double): FloatArray {
        val halfRad = Math.toRadians(deg) * 0.5
        val s = sin(halfRad)
        return floatArrayOf(
            cos(halfRad).toFloat(),
            (ax * s).toFloat(),
            (ay * s).toFloat(),
            (az * s).toFloat(),
        )
    }

    @Test
    fun heldFifteenDegreeTiltDecaysBelowFivePercentOfPeakAfterTenSeconds() {
        val filter = MotionFilter()
        // Initial reference at identity
        assertEquals(0f to 0f, filter.update(1f, 0f, 0f, 0f, dtSec = 1f / 60f))

        val tilted = axisAngleQuat(0.0, 1.0, 0.0, 15.0)
        var peakX = 0f
        var lastX = 0f
        val dt = 1f / 60f
        for (i in 0 until 600) {
            val (gx, gy) = filter.update(tilted[0], tilted[1], tilted[2], tilted[3], dtSec = dt)
            if (abs(gx) > peakX) peakX = abs(gx)
            lastX = abs(gx)
            assertEquals(0f, gy, 1e-4f)
        }
        assertTrue("Expected noticeable peak, got $peakX", peakX > 0.5f)
        assertTrue(
            "Expected held tilt to decay below 5% of peak ($peakX), got $lastX",
            lastX < peakX * 0.05f,
        )
    }

    @Test
    fun shortestArcSlerpHandlesAntipodalQuaternionSignFlipWithoutSpinning() {
        val filter = MotionFilter()
        val ref = axisAngleQuat(0.0, 1.0, 0.0, 10.0)
        filter.update(ref[0], ref[1], ref[2], ref[3], dtSec = 1f / 60f)

        // Negate the quaternion representing a 15 deg tilt so dot(q_ref, q_now) < 0.
        val tiltedNeg = axisAngleQuat(0.0, 1.0, 0.0, 15.0).map { -it }
        var lastX = 0f
        for (i in 0 until 600) {
            val (gx, gy) = filter.update(
                tiltedNeg[0],
                tiltedNeg[1],
                tiltedNeg[2],
                tiltedNeg[3],
                dtSec = 1f / 60f,
            )
            assertTrue("Output jumped unexpectedly: $gx", abs(gx) <= 0.3f)
            assertEquals(0f, gy, 1e-4f)
            lastX = gx
        }
        assertTrue("Expected smooth decay to near zero, got $lastX", abs(lastX) < 0.02f)
    }

    @Test
    fun resetReferencePreventsJumpOnGateReopen() {
        val filter = MotionFilter()
        filter.update(1f, 0f, 0f, 0f, dtSec = 1f / 60f)
        val firstTilt = axisAngleQuat(0.0, 1.0, 0.0, 20.0)
        val beforeClose = filter.update(firstTilt[0], firstTilt[1], firstTilt[2], firstTilt[3], dtSec = 0.2f)
        assertTrue(abs(beforeClose.first) > 0.5f)

        // Close and reopen gate while device is held at a completely different 45 deg angle.
        filter.resetReference()
        val reopenTilt = axisAngleQuat(1.0, 0.0, 0.0, 45.0)
        val afterOpen = filter.update(reopenTilt[0], reopenTilt[1], reopenTilt[2], reopenTilt[3], dtSec = 1f / 60f)
        assertEquals(0f, afterOpen.first, 1e-6f)
        assertEquals(0f, afterOpen.second, 1e-6f)
    }

    @Test
    fun displayRotationRemapsYawAndPitchForAllFourRotations() {
        // Pure positive rotation around local +Y (rotY = +10 deg, rotX = 0).
        val qYaw = axisAngleQuat(0.0, 1.0, 0.0, 10.0)
        // Expected magnitude after a single step at dt=0.08s: 0.5 * (1 - e^-1).
        val expectedMag = 0.5f * (1f - Math.exp(-1.0).toFloat())

        fun sampleFor(rotation: DisplayRotation): Pair<Float, Float> {
            val f = MotionFilter()
            f.update(1f, 0f, 0f, 0f, dtSec = 0f, rotation = rotation)
            return f.update(qYaw[0], qYaw[1], qYaw[2], qYaw[3], dtSec = 0.080f, rotation = rotation)
        }

        val r0 = sampleFor(DisplayRotation.ROTATION_0)
        assertEquals(expectedMag, r0.first, 1e-3f)
        assertEquals(0f, r0.second, 1e-3f)

        val r90 = sampleFor(DisplayRotation.ROTATION_90)
        assertEquals(0f, r90.first, 1e-3f)
        assertEquals(-expectedMag, r90.second, 1e-3f)

        val r180 = sampleFor(DisplayRotation.ROTATION_180)
        assertEquals(-expectedMag, r180.first, 1e-3f)
        assertEquals(0f, r180.second, 1e-3f)

        val r270 = sampleFor(DisplayRotation.ROTATION_270)
        assertEquals(0f, r270.first, 1e-3f)
        assertEquals(expectedMag, r270.second, 1e-3f)

        assertEquals(DisplayRotation.ROTATION_0, DisplayRotation.fromSurfaceRotation(0))
        assertEquals(DisplayRotation.ROTATION_90, DisplayRotation.fromSurfaceRotation(1))
        assertEquals(DisplayRotation.ROTATION_180, DisplayRotation.fromSurfaceRotation(2))
        assertEquals(DisplayRotation.ROTATION_270, DisplayRotation.fromSurfaceRotation(3))
    }

    @Test
    fun zeroSensitivityOutputsZero() {
        val filter = MotionFilter()
        filter.update(1f, 0f, 0f, 0f, dtSec = 0f, sensitivity = 0f)
        val q = axisAngleQuat(1.0, 1.0, 0.0, 25.0)
        val out = FloatArray(2)
        filter.onSensorQuaternion(q[0], q[1], q[2], q[3])
        filter.sampleAt(100_000_000L, sensitivity = 0f, rotation = DisplayRotation.ROTATION_0, out = out)
        assertEquals(0f, out[0], 0f)
        assertEquals(0f, out[1], 0f)
    }

    @Test
    fun linearAccelerationRemapsWithDisplayRotationAndUnfilteredAngularVelocityWorksPastClamp() {
        fun sampleAccel(rotation: DisplayRotation): Pair<Float, Float> {
            val f = MotionFilter()
            val gyro = FloatArray(2)
            val drive = FloatArray(2)
            f.onLinearAcceleration(10.35f, 0f) // net +10 m/s^2 on device +X after 0.35 deadzone
            f.sampleAt(1_000_000_000L, sensitivity = 1f, rotation = rotation, gyroOut = gyro, physicsDriveOut = drive)
            return drive[0] to drive[1]
        }

        val expected = -10f * MotionFilter.LINEAR_ACCEL_DRIVE_SCALE
        val r0 = sampleAccel(DisplayRotation.ROTATION_0)
        assertEquals(expected, r0.first, 1e-3f)
        assertEquals(0f, r0.second, 1e-3f)

        val r90 = sampleAccel(DisplayRotation.ROTATION_90)
        assertEquals(0f, r90.first, 1e-3f)
        assertEquals(expected, r90.second, 1e-3f)

        val r180 = sampleAccel(DisplayRotation.ROTATION_180)
        assertEquals(-expected, r180.first, 1e-3f)
        assertEquals(0f, r180.second, 1e-3f)

        val r270 = sampleAccel(DisplayRotation.ROTATION_270)
        assertEquals(0f, r270.first, 1e-3f)
        assertEquals(-expected, r270.second, 1e-3f)

        // Unfiltered angular velocity must remain responsive even past uGyro's 20-degree clamp.
        val f = MotionFilter()
        val gyro = FloatArray(2)
        val drive = FloatArray(2)
        val q25 = axisAngleQuat(0.0, 1.0, 0.0, 25.0)
        val q35 = axisAngleQuat(0.0, 1.0, 0.0, 35.0)
        f.onSensorQuaternion(1f, 0f, 0f, 0f)
        f.sampleAt(1_000_000_000L, 1f, DisplayRotation.ROTATION_0, gyro, drive)
        f.onSensorQuaternion(q25[0], q25[1], q25[2], q25[3])
        f.sampleAt(1_100_000_000L, 1f, DisplayRotation.ROTATION_0, gyro, drive)
        f.onSensorQuaternion(q35[0], q35[1], q35[2], q35[3])
        f.sampleAt(1_200_000_000L, 1f, DisplayRotation.ROTATION_0, gyro, drive)
        // +10 deg in 0.1s = 5.0 gyro-units/s (not clamped to 0 by the 20 deg targetX clamp)
        assertTrue("Expected strong unfiltered angular drive past 20 deg clamp, got ${drive[0]}", drive[0] > 4.0f)
    }
}
