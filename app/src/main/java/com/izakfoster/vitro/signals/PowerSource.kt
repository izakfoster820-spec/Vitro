package com.izakfoster.vitro.signals

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.Closeable

/**
 * Android battery, power-saver, and thermal status observer feeding [PowerGovernor] (§4.3).
 */
class PowerSource(
    context: Context,
    private val onSnapshotChanged: ((PowerSnapshot) -> Unit)? = null,
) : Closeable {
    private val appContext: Context = context.applicationContext ?: context
    private val powerManager: PowerManager? = appContext.getSystemService(PowerManager::class.java)
    private val lock = Any()

    private val _snapshot = MutableStateFlow(PowerSnapshot())
    val snapshot: StateFlow<PowerSnapshot> = _snapshot.asStateFlow()

    private var started: Boolean = false
    private var closed: Boolean = false
    private var receiverRegistered: Boolean = false
    private var thermalRegistered: Boolean = false

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            when (action) {
                Intent.ACTION_BATTERY_CHANGED -> {
                    val (percent, charging) = parseBatteryIntent(intent)
                    updateSnapshot { current ->
                        current.copy(batteryPercent = percent, isCharging = charging)
                    }
                }
                PowerManager.ACTION_POWER_SAVE_MODE_CHANGED -> {
                    val powerSave = runCatching { powerManager?.isPowerSaveMode == true }.getOrDefault(false)
                    updateSnapshot { current ->
                        current.copy(isPowerSaveMode = powerSave)
                    }
                }
            }
        }
    }

    private val thermalListener = PowerManager.OnThermalStatusChangedListener { status ->
        val level = mapThermalStatus(status)
        val rawStatus = mapRawThermalStatus(status)
        updateSnapshot { current ->
            current.copy(thermalLevel = level, thermalStatus = rawStatus)
        }
    }

    fun currentSnapshot(): PowerSnapshot = _snapshot.value

    fun start() {
        val initial: PowerSnapshot
        synchronized(lock) {
            if (started || closed) return
            started = true

            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_BATTERY_CHANGED)
                addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
            }
            val stickyFromRegister = runCatching {
                val intent = ContextCompat.registerReceiver(
                    appContext,
                    receiver,
                    filter,
                    ContextCompat.RECEIVER_NOT_EXPORTED,
                )
                receiverRegistered = true
                intent
            }.getOrNull()

            val stickyBattery = if (stickyFromRegister?.action == Intent.ACTION_BATTERY_CHANGED) {
                stickyFromRegister
            } else {
                runCatching {
                    ContextCompat.registerReceiver(
                        appContext,
                        null,
                        IntentFilter(Intent.ACTION_BATTERY_CHANGED),
                        ContextCompat.RECEIVER_NOT_EXPORTED,
                    )
                }.getOrNull()
            }

            val (percent, charging) = parseBatteryIntent(stickyBattery)
            val powerSave = runCatching { powerManager?.isPowerSaveMode == true }.getOrDefault(false)
            val pm = powerManager
            val rawThermalCode: Int? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && pm != null) {
                runCatching { pm.currentThermalStatus }.getOrNull()
            } else {
                null
            }
            val thermal = rawThermalCode?.let(::mapThermalStatus) ?: ThermalLevel.NONE
            val thermalStatus = rawThermalCode?.let(::mapRawThermalStatus) ?: ThermalStatus.UNAVAILABLE

            initial = PowerSnapshot(
                batteryPercent = percent,
                isCharging = charging,
                isPowerSaveMode = powerSave,
                thermalLevel = thermal,
                thermalStatus = thermalStatus,
            )
            _snapshot.value = initial

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && pm != null) {
                try {
                    pm.addThermalStatusListener(appContext.mainExecutor, thermalListener)
                    thermalRegistered = true
                } catch (_: Throwable) {
                    // Best-effort thermal monitoring.
                }
            }
        }
        onSnapshotChanged?.invoke(initial)
    }

    override fun close() {
        val unregisterRx: Boolean
        val unregisterThermal: Boolean
        synchronized(lock) {
            if (closed) return
            closed = true
            unregisterRx = receiverRegistered
            receiverRegistered = false
            unregisterThermal = thermalRegistered
            thermalRegistered = false
        }
        if (unregisterRx) {
            try {
                appContext.unregisterReceiver(receiver)
            } catch (_: Throwable) {
                // Already unregistered or tearing down.
            }
        }
        if (unregisterThermal) {
            try {
                powerManager?.removeThermalStatusListener(thermalListener)
            } catch (_: Throwable) {
                // Best-effort cleanup.
            }
        }
    }

    private fun updateSnapshot(transform: (PowerSnapshot) -> PowerSnapshot) {
        val next: PowerSnapshot
        synchronized(lock) {
            if (closed) return
            val updated = transform(_snapshot.value)
            if (updated == _snapshot.value) return
            _snapshot.value = updated
            next = updated
        }
        onSnapshotChanged?.invoke(next)
    }

    companion object {
        fun parseBatteryIntent(intent: Intent?): Pair<Int, Boolean> {
            if (intent == null) return -1 to false
            val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
            val percent = if (level >= 0 && scale > 0) {
                ((level * 100f) / scale.toFloat()).toInt().coerceIn(0, 100)
            } else {
                -1
            }
            val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
            val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
            val charging = plugged != 0 ||
                status == BatteryManager.BATTERY_STATUS_CHARGING ||
                status == BatteryManager.BATTERY_STATUS_FULL
            return percent to charging
        }

        fun mapThermalStatus(status: Int): ThermalLevel = when {
            status >= PowerManager.THERMAL_STATUS_CRITICAL -> ThermalLevel.CRITICAL
            status == PowerManager.THERMAL_STATUS_SEVERE -> ThermalLevel.SEVERE
            status == PowerManager.THERMAL_STATUS_MODERATE -> ThermalLevel.MODERATE
            status == PowerManager.THERMAL_STATUS_LIGHT -> ThermalLevel.LIGHT
            else -> ThermalLevel.NONE
        }

        fun mapRawThermalStatus(status: Int): ThermalStatus = when (status) {
            PowerManager.THERMAL_STATUS_NONE -> ThermalStatus.NONE
            PowerManager.THERMAL_STATUS_LIGHT -> ThermalStatus.LIGHT
            PowerManager.THERMAL_STATUS_MODERATE -> ThermalStatus.MODERATE
            PowerManager.THERMAL_STATUS_SEVERE -> ThermalStatus.SEVERE
            PowerManager.THERMAL_STATUS_CRITICAL -> ThermalStatus.CRITICAL
            PowerManager.THERMAL_STATUS_EMERGENCY -> ThermalStatus.EMERGENCY
            PowerManager.THERMAL_STATUS_SHUTDOWN -> ThermalStatus.SHUTDOWN
            else -> ThermalStatus.UNAVAILABLE
        }
    }
}
