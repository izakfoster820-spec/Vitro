package com.izakfoster.vitro.signals

import com.izakfoster.vitro.gl.TierProfile

enum class ThermalLevel {
    NONE,
    LIGHT,
    MODERATE,
    SEVERE,
    CRITICAL,
}

/**
 * Raw Android OS thermal status (`PowerManager.getCurrentThermalStatus()`, API 29+), kept
 * separate from measured rendering performance and explicitly reporting [UNAVAILABLE] ("N/A")
 * when unsupported or unreadable. Note: OS thermal status alone does not prove GPU throttling.
 */
enum class ThermalStatus(val label: String) {
    NONE("None"),
    LIGHT("Light"),
    MODERATE("Moderate"),
    SEVERE("Severe"),
    CRITICAL("Critical"),
    EMERGENCY("Emergency"),
    SHUTDOWN("Shutdown"),
    UNAVAILABLE("N/A"),
}

data class PowerSnapshot(
    val batteryPercent: Int = 100,
    val isCharging: Boolean = false,
    val isPowerSaveMode: Boolean = false,
    val thermalLevel: ThermalLevel = ThermalLevel.NONE,
    val thermalStatus: ThermalStatus = ThermalStatus.UNAVAILABLE,
)

data class PowerDecision(
    val effectiveTier: TierProfile,
    val governorCap: TierProfile?,
    val reason: String?,
)

/**
 * Pure JVM battery hysteresis and thermal tier governor (§4.3).
 */
class PowerGovernor {
    private var batteryLowLatched: Boolean = false

    @Synchronized
    fun evaluate(
        userTier: TierProfile,
        autoBattery: Boolean,
        snapshot: PowerSnapshot,
        autoAdaptive: Boolean = false,
    ): PowerDecision {
        if (!autoBattery) {
            batteryLowLatched = false
        } else {
            val levelKnown = snapshot.batteryPercent in 0..100
            if (levelKnown && snapshot.batteryPercent <= BATTERY_LOW_ENGAGE_PERCENT && !snapshot.isCharging) {
                batteryLowLatched = true
            }
            if (snapshot.isCharging || (levelKnown && snapshot.batteryPercent >= BATTERY_LOW_RELEASE_PERCENT)) {
                batteryLowLatched = false
            }
        }

        val batteryLowActive = autoBattery && batteryLowLatched
        val powerSaveActive = autoBattery && snapshot.isPowerSaveMode
        val batteryCap = if (batteryLowActive || powerSaveActive) TierProfile.BATTERY else null

        val thermalCap: TierProfile? = when (snapshot.thermalLevel) {
            ThermalLevel.SEVERE, ThermalLevel.CRITICAL -> TierProfile.BATTERY
            ThermalLevel.MODERATE -> if (autoAdaptive) {
                when (userTier) {
                    TierProfile.ULTRA -> TierProfile.BALANCED
                    TierProfile.BALANCED -> TierProfile.BATTERY
                    TierProfile.BATTERY -> TierProfile.BATTERY
                }
            } else {
                null
            }
            ThermalLevel.NONE, ThermalLevel.LIGHT -> null
        }

        val governorCap = listOfNotNull(batteryCap, thermalCap).minOrNull()
        val effectiveTier = if (governorCap != null) minOf(userTier, governorCap) else userTier
        val reason = when {
            governorCap == null -> null
            thermalCap != null && (batteryCap == null || thermalCap <= batteryCap) -> REASON_THERMAL
            powerSaveActive && !batteryLowActive -> REASON_POWER_SAVER
            batteryLowActive -> "Auto: battery ${snapshot.batteryPercent}%"
            else -> REASON_THERMAL
        }

        return PowerDecision(
            effectiveTier = effectiveTier,
            governorCap = governorCap,
            reason = reason,
        )
    }

    companion object {
        const val BATTERY_LOW_ENGAGE_PERCENT: Int = 20
        const val BATTERY_LOW_RELEASE_PERCENT: Int = 25
        const val REASON_POWER_SAVER: String = "Power saver"
        const val REASON_THERMAL: String = "Thermal"
    }
}
