package com.izakfoster.vitro.signals

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import java.io.Closeable
import kotlin.math.sqrt

/**
 * Android sensor adapter feeding [MotionFilter] (§4.2).
 *
 * Prefers `TYPE_GAME_ROTATION_VECTOR` at `SENSOR_DELAY_GAME`, falling back to
 * `TYPE_ROTATION_VECTOR` -> `TYPE_ACCELEROMETER` tilt -> neutral `(0, 0)`.
 * Strictly registered only while active (gate open and sensitivity > 0).
 */
class MotionSource(
    context: Context,
    private val filter: MotionFilter,
) : Closeable {
    private val appContext: Context = context.applicationContext ?: context
    private val sensorManager: SensorManager? = appContext.getSystemService(SensorManager::class.java)
    private val sensor: Sensor? = selectSensor(sensorManager)
    private val linearAccelSensor: Sensor? = sensorManager?.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)
    private val lock = Any()
    private val quatBuf = FloatArray(4)

    private var registered: Boolean = false
    private var closed: Boolean = false

    private val listener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            when (event.sensor.type) {
                Sensor.TYPE_GAME_ROTATION_VECTOR,
                Sensor.TYPE_ROTATION_VECTOR,
                -> {
                    if (event.values.size < 3) return
                    SensorManager.getQuaternionFromVector(quatBuf, event.values)
                    filter.onSensorQuaternion(quatBuf[0], quatBuf[1], quatBuf[2], quatBuf[3])
                }
                Sensor.TYPE_ACCELEROMETER -> {
                    if (event.values.size < 3) return
                    val ax = event.values[0]
                    val ay = event.values[1]
                    val az = event.values[2]
                    val norm = sqrt(ax * ax + ay * ay + az * az)
                    if (norm < MIN_ACCEL_NORM || !norm.isFinite()) return
                    val inv = 1f / norm
                    val ux = ax * inv
                    val uy = ay * inv
                    val uz = az * inv
                    // Shortest quaternion rotating gravity direction u to (0, 0, 1).
                    if (uz < -0.9999f) {
                        filter.onSensorQuaternion(0f, 1f, 0f, 0f)
                    } else {
                        filter.onSensorQuaternion(1f + uz, uy, -ux, 0f)
                    }
                }
                Sensor.TYPE_LINEAR_ACCELERATION -> {
                    if (event.values.size < 2) return
                    filter.onLinearAcceleration(event.values[0], event.values[1])
                }
            }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    fun setActive(active: Boolean) = synchronized(lock) {
        if (active && closed) return@synchronized
        if (active == registered) return@synchronized

        if (active) {
            filter.resetReference()
            val rotationOk = sensor?.let { targetSensor ->
                runCatching {
                    sensorManager?.registerListener(listener, targetSensor, SensorManager.SENSOR_DELAY_GAME) == true
                }.getOrDefault(false)
            } ?: false
            val accelOk = linearAccelSensor?.let { accelSensor ->
                runCatching {
                    sensorManager?.registerListener(listener, accelSensor, SensorManager.SENSOR_DELAY_GAME) == true
                }.getOrDefault(false)
            } ?: false
            registered = rotationOk || accelOk
        } else {
            if (registered) {
                try {
                    sensorManager?.unregisterListener(listener)
                } catch (_: Throwable) {
                    // Best-effort unregister.
                }
                registered = false
            }
            filter.resetReference()
        }
    }

    override fun close() {
        synchronized(lock) {
            closed = true
        }
        setActive(false)
    }

    private fun selectSensor(manager: SensorManager?): Sensor? {
        if (manager == null) return null
        return manager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
            ?: manager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
            ?: manager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    }

    companion object {
        private const val MIN_ACCEL_NORM: Float = 1e-3f
    }
}
