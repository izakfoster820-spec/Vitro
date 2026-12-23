package com.izakfoster.vitro.signals

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class SpringPhysicsTest {

    @Test
    fun initialSampleAndHeldGyroStayAtRest() {
        val physics = SpringPhysics()
        val out = FloatArray(2)

        physics.sampleAt(1_000_000_000L, gyroX = 0.5f, gyroY = -0.3f, out = out)
        assertEquals(0f, out[0], 1e-6f)
        assertEquals(0f, out[1], 1e-6f)

        var now = 1_000_000_000L
        for (i in 0 until 60) {
            now += 16_666_667L
            physics.sampleAt(now, gyroX = 0.5f, gyroY = -0.3f, out = out)
            assertEquals(0f, out[0], 1e-6f)
            assertEquals(0f, out[1], 1e-6f)
        }
    }

    @Test
    fun velocityImpulseDeflectsAndSettlesWithoutRubberyOvershoot() {
        val physics = SpringPhysics()
        val out = FloatArray(2)
        val dt = 1f / 60f

        physics.step(gyroX = 0f, gyroY = 0f, dtSec = dt, out = out)
        var gyroX = 0f
        var peakX = 0f
        var minAfterPeak = 0f
        var peaked = false

        for (i in 0 until 150) {
            if (i < 15) {
                gyroX += 2.0f * dt
            }
            physics.step(gyroX = gyroX, gyroY = 0f, dtSec = dt, out = out)
            assertTrue("Output must stay in [-1, 1], got ${out[0]}", out[0] in -1f..1f)
            assertEquals(0f, out[1], 1e-6f)
            if (out[0] > peakX) {
                peakX = out[0]
            } else if (out[0] < peakX - 1e-4f) {
                peaked = true
            }
            if (peaked && out[0] < minAfterPeak) {
                minAfterPeak = out[0]
            }
        }

        assertTrue("Expected noticeable positive deflection, got $peakX", peakX > 0.15f)
        assertTrue("Overdamped spring must not overshoot negative, got $minAfterPeak", minAfterPeak >= -1e-4f)
        assertTrue("Expected spring to settle back near zero, got ${out[0]}", abs(out[0]) < 0.01f)
    }

    @Test
    fun extremeInputsNaNInfAndLongStallsStayClampedAndFinite() {
        val physics = SpringPhysics()
        val out = FloatArray(2)

        physics.step(0f, 0f, 1f / 60f, out)
        physics.step(1000f, -1000f, 0.001f, out)
        assertTrue(out[0].isFinite() && out[0] in -1f..1f)
        assertTrue(out[1].isFinite() && out[1] in -1f..1f)

        // Drive hard into both clamps repeatedly.
        for (i in 0 until 30) {
            physics.step(100f * (i + 1), -100f * (i + 1), 1f / 60f, out)
            assertTrue("physicsX out of bounds: ${out[0]}", out[0] in -1f..1f)
            assertTrue("physicsY out of bounds: ${out[1]}", out[1] in -1f..1f)
        }
        assertEquals(1f, out[0], 1e-6f)
        assertEquals(-1f, out[1], 1e-6f)

        // Inject NaN / Inf / negative dt / huge frame stall.
        physics.step(Float.NaN, Float.POSITIVE_INFINITY, 5.0f, out)
        assertTrue(out[0].isFinite() && out[0] in -1f..1f)
        assertTrue(out[1].isFinite() && out[1] in -1f..1f)

        physics.step(0f, 0f, -0.5f, out)
        assertTrue(out[0].isFinite() && out[0] in -1f..1f)
        assertTrue(out[1].isFinite() && out[1] in -1f..1f)

        physics.reset()
        physics.step(0.2f, 0.2f, 1f / 60f, out)
        assertEquals(0f, out[0], 1e-6f)
        assertEquals(0f, out[1], 1e-6f)
    }

    @Test
    fun responseIsConsistentAcross30Hz60HzAnd120Hz() {
        fun measurePeak(hz: Int): Float {
            val physics = SpringPhysics()
            val out = FloatArray(2)
            val dt = 1f / hz
            physics.step(0f, 0f, dt, out)
            var peak = 0f
            var gyro = 0f
            val totalSteps = (hz * 1.5f).toInt()
            val driveSteps = (hz * 0.25f).toInt()
            for (i in 0 until totalSteps) {
                if (i < driveSteps) {
                    gyro += 2.0f * dt
                }
                physics.step(gyro, 0f, dt, out)
                if (out[0] > peak) peak = out[0]
            }
            return peak
        }

        val p30 = measurePeak(30)
        val p60 = measurePeak(60)
        val p120 = measurePeak(120)
        assertTrue("30Hz ($p30) and 60Hz ($p60) peaks diverged too much", abs(p30 - p60) < 0.05f)
        assertTrue("60Hz ($p60) and 120Hz ($p120) peaks diverged too much", abs(p60 - p120) < 0.02f)
    }

    @Test
    fun linearShakeAndUnfilteredTiltDriveReachTargetRangeAndSettleCleanly() {
        val filter = MotionFilter()
        val physics = SpringPhysics()
        val gyroOut = FloatArray(2)
        val driveOut = FloatArray(2)
        val physOut = FloatArray(2)
        val dtNanos = 16_666_667L
        var now = 1_000_000_000L

        // Stationary IMU noise below deadzone must produce zero drive and zero physics.
        filter.onSensorQuaternion(1f, 0f, 0f, 0f)
        for (i in 0 until 20) {
            filter.onLinearAcceleration(0.18f, -0.15f)
            filter.sampleAt(now, 1f, DisplayRotation.ROTATION_0, gyroOut, driveOut)
            physics.sampleDriveAt(now, driveOut[0], driveOut[1], physOut)
            assertEquals(0f, driveOut[0], 1e-6f)
            assertEquals(0f, physOut[0], 1e-6f)
            now += dtNanos
        }

        // Pure translational shake (zero rotation!) must still drive uPhysics into [0.35, 1.0].
        var shakePeak = 0f
        var minAfterShake = 0f
        var shakePeaked = false
        for (i in 0 until 150) {
            if (i < 10) {
                filter.onLinearAcceleration(-9.5f, 0f)
            }
            filter.sampleAt(now, 1f, DisplayRotation.ROTATION_0, gyroOut, driveOut)
            physics.sampleDriveAt(now, driveOut[0], driveOut[1], physOut)
            assertTrue(physOut[0] in -1f..1f)
            if (physOut[0] > shakePeak) {
                shakePeak = physOut[0]
            } else if (physOut[0] < shakePeak - 1e-4f) {
                shakePeaked = true
            }
            if (shakePeaked && physOut[0] < minAfterShake) {
                minAfterShake = physOut[0]
            }
            now += dtNanos
        }
        assertTrue("Expected linear shake peak in [0.35, 1.0], got $shakePeak", shakePeak in 0.35f..1.0f)
        assertTrue("Shake settle must not overshoot rubberily, got $minAfterShake", minAfterShake >= -1e-4f)
        assertTrue("Expected shake to settle near zero, got ${physOut[0]}", abs(physOut[0]) < 0.01f)
    }
}
