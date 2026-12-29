package com.izakfoster.vitro.signals

import com.izakfoster.vitro.gl.TierProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PowerGovernorTest {

    @Test
    fun batteryHysteresisEngagesAtTwentyHoldsThroughTwentyFourAndRestoresAtTwentyFive() {
        val governor = PowerGovernor()

        val d21 = governor.evaluate(
            TierProfile.ULTRA,
            autoBattery = true,
            PowerSnapshot(batteryPercent = 21, isCharging = false, isPowerSaveMode = false),
        )
        assertEquals(TierProfile.ULTRA, d21.effectiveTier)
        assertNull(d21.governorCap)
        assertNull(d21.reason)

        val d20 = governor.evaluate(
            TierProfile.ULTRA,
            autoBattery = true,
            PowerSnapshot(batteryPercent = 20, isCharging = false, isPowerSaveMode = false),
        )
        assertEquals(TierProfile.BATTERY, d20.effectiveTier)
        assertEquals(TierProfile.BATTERY, d20.governorCap)
        assertEquals("Auto: battery 20%", d20.reason)

        val d22 = governor.evaluate(
            TierProfile.ULTRA,
            autoBattery = true,
            PowerSnapshot(batteryPercent = 22, isCharging = false, isPowerSaveMode = false),
        )
        assertEquals(TierProfile.BATTERY, d22.effectiveTier)
        assertEquals("Auto: battery 22%", d22.reason)

        val d24 = governor.evaluate(
            TierProfile.BALANCED,
            autoBattery = true,
            PowerSnapshot(batteryPercent = 24, isCharging = false, isPowerSaveMode = false),
        )
        assertEquals(TierProfile.BATTERY, d24.effectiveTier)
        assertEquals("Auto: battery 24%", d24.reason)

        val d25 = governor.evaluate(
            TierProfile.ULTRA,
            autoBattery = true,
            PowerSnapshot(batteryPercent = 25, isCharging = false, isPowerSaveMode = false),
        )
        assertEquals(TierProfile.ULTRA, d25.effectiveTier)
        assertNull(d25.governorCap)
        assertNull(d25.reason)
    }

    @Test
    fun chargingRestoresUnlessPowerSaveModeIsActive() {
        val governor = PowerGovernor()

        governor.evaluate(
            TierProfile.BALANCED,
            autoBattery = true,
            PowerSnapshot(batteryPercent = 18, isCharging = false, isPowerSaveMode = false),
        )
        val chargingOnly = governor.evaluate(
            TierProfile.BALANCED,
            autoBattery = true,
            PowerSnapshot(batteryPercent = 18, isCharging = true, isPowerSaveMode = false),
        )
        assertEquals(TierProfile.BALANCED, chargingOnly.effectiveTier)
        assertNull(chargingOnly.governorCap)
        assertNull(chargingOnly.reason)

        val chargingWithPowerSave = governor.evaluate(
            TierProfile.ULTRA,
            autoBattery = true,
            PowerSnapshot(batteryPercent = 18, isCharging = true, isPowerSaveMode = true),
        )
        assertEquals(TierProfile.BATTERY, chargingWithPowerSave.effectiveTier)
        assertEquals(PowerGovernor.REASON_POWER_SAVER, chargingWithPowerSave.reason)

        val autoOff = governor.evaluate(
            TierProfile.ULTRA,
            autoBattery = false,
            PowerSnapshot(batteryPercent = 10, isCharging = false, isPowerSaveMode = true),
        )
        assertEquals(TierProfile.ULTRA, autoOff.effectiveTier)
        assertNull(autoOff.governorCap)
        assertNull(autoOff.reason)
    }

    @Test
    fun thermalModerateDropsOneTierAndSevereOrCriticalForceBattery() {
        val governor = PowerGovernor()

        val moderateUltra = governor.evaluate(
            TierProfile.ULTRA,
            autoBattery = false,
            PowerSnapshot(thermalLevel = ThermalLevel.MODERATE),
        )
        assertEquals(TierProfile.BALANCED, moderateUltra.effectiveTier)
        assertEquals(TierProfile.BALANCED, moderateUltra.governorCap)
        assertEquals(PowerGovernor.REASON_THERMAL, moderateUltra.reason)

        val moderateBalanced = governor.evaluate(
            TierProfile.BALANCED,
            autoBattery = false,
            PowerSnapshot(thermalLevel = ThermalLevel.MODERATE),
        )
        assertEquals(TierProfile.BATTERY, moderateBalanced.effectiveTier)
        assertEquals(PowerGovernor.REASON_THERMAL, moderateBalanced.reason)

        val moderateBattery = governor.evaluate(
            TierProfile.BATTERY,
            autoBattery = false,
            PowerSnapshot(thermalLevel = ThermalLevel.MODERATE),
        )
        assertEquals(TierProfile.BATTERY, moderateBattery.effectiveTier)
        assertEquals(PowerGovernor.REASON_THERMAL, moderateBattery.reason)

        val severe = governor.evaluate(
            TierProfile.ULTRA,
            autoBattery = false,
            PowerSnapshot(thermalLevel = ThermalLevel.SEVERE),
        )
        assertEquals(TierProfile.BATTERY, severe.effectiveTier)
        assertEquals(PowerGovernor.REASON_THERMAL, severe.reason)

        val critical = governor.evaluate(
            TierProfile.ULTRA,
            autoBattery = false,
            PowerSnapshot(thermalLevel = ThermalLevel.CRITICAL),
        )
        assertEquals(TierProfile.BATTERY, critical.effectiveTier)
        assertEquals(PowerGovernor.REASON_THERMAL, critical.reason)

        val light = governor.evaluate(
            TierProfile.ULTRA,
            autoBattery = false,
            PowerSnapshot(thermalLevel = ThermalLevel.LIGHT),
        )
        assertEquals(TierProfile.ULTRA, light.effectiveTier)
        assertNull(light.reason)
    }

    @Test
    fun rawThermalStatusMappingDistinguishesSupportedStatesFromUnavailable() {
        assertEquals(ThermalStatus.NONE, PowerSource.mapRawThermalStatus(0))
        assertEquals(ThermalStatus.LIGHT, PowerSource.mapRawThermalStatus(1))
        assertEquals(ThermalStatus.MODERATE, PowerSource.mapRawThermalStatus(2))
        assertEquals(ThermalStatus.SEVERE, PowerSource.mapRawThermalStatus(3))
        assertEquals(ThermalStatus.CRITICAL, PowerSource.mapRawThermalStatus(4))
        assertEquals(ThermalStatus.EMERGENCY, PowerSource.mapRawThermalStatus(5))
        assertEquals(ThermalStatus.SHUTDOWN, PowerSource.mapRawThermalStatus(6))
        assertEquals(ThermalStatus.UNAVAILABLE, PowerSource.mapRawThermalStatus(-1))
        assertEquals(ThermalStatus.UNAVAILABLE, PowerSource.mapRawThermalStatus(99))
        assertEquals("N/A", ThermalStatus.UNAVAILABLE.label)
    }
}
