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
    fun thermalModerateStepsDownOnlyWhenAutoAdaptiveOnAndSevereOrCriticalAlwaysForceBattery() {
        val governor = PowerGovernor()

        // MODERATE + autoAdaptive = false (default and explicit) must not step down.
        for (tier in TierProfile.entries) {
            val defaultOff = governor.evaluate(
                tier,
                autoBattery = false,
                PowerSnapshot(thermalLevel = ThermalLevel.MODERATE),
            )
            assertEquals(tier, defaultOff.effectiveTier)
            assertNull(defaultOff.governorCap)
            assertNull(defaultOff.reason)

            val explicitOff = governor.evaluate(
                tier,
                autoBattery = false,
                PowerSnapshot(thermalLevel = ThermalLevel.MODERATE),
                autoAdaptive = false,
            )
            assertEquals(tier, explicitOff.effectiveTier)
            assertNull(explicitOff.governorCap)
            assertNull(explicitOff.reason)
        }

        // MODERATE + autoAdaptive = true steps down one tier.
        val moderateUltra = governor.evaluate(
            TierProfile.ULTRA,
            autoBattery = false,
            PowerSnapshot(thermalLevel = ThermalLevel.MODERATE),
            autoAdaptive = true,
        )
        assertEquals(TierProfile.BALANCED, moderateUltra.effectiveTier)
        assertEquals(TierProfile.BALANCED, moderateUltra.governorCap)
        assertEquals(PowerGovernor.REASON_THERMAL, moderateUltra.reason)

        val moderateBalanced = governor.evaluate(
            TierProfile.BALANCED,
            autoBattery = false,
            PowerSnapshot(thermalLevel = ThermalLevel.MODERATE),
            autoAdaptive = true,
        )
        assertEquals(TierProfile.BATTERY, moderateBalanced.effectiveTier)
        assertEquals(TierProfile.BATTERY, moderateBalanced.governorCap)
        assertEquals(PowerGovernor.REASON_THERMAL, moderateBalanced.reason)

        val moderateBattery = governor.evaluate(
            TierProfile.BATTERY,
            autoBattery = false,
            PowerSnapshot(thermalLevel = ThermalLevel.MODERATE),
            autoAdaptive = true,
        )
        assertEquals(TierProfile.BATTERY, moderateBattery.effectiveTier)
        assertEquals(TierProfile.BATTERY, moderateBattery.governorCap)
        assertEquals(PowerGovernor.REASON_THERMAL, moderateBattery.reason)

        // SEVERE and CRITICAL override unconditionally regardless of autoAdaptive.
        for (adaptive in listOf(false, true)) {
            for (level in listOf(ThermalLevel.SEVERE, ThermalLevel.CRITICAL)) {
                val decision = governor.evaluate(
                    TierProfile.ULTRA,
                    autoBattery = false,
                    PowerSnapshot(thermalLevel = level),
                    autoAdaptive = adaptive,
                )
                assertEquals(TierProfile.BATTERY, decision.effectiveTier)
                assertEquals(TierProfile.BATTERY, decision.governorCap)
                assertEquals(PowerGovernor.REASON_THERMAL, decision.reason)
            }

            // LIGHT has no effect regardless of autoAdaptive.
            val light = governor.evaluate(
                TierProfile.ULTRA,
                autoBattery = false,
                PowerSnapshot(thermalLevel = ThermalLevel.LIGHT),
                autoAdaptive = adaptive,
            )
            assertEquals(TierProfile.ULTRA, light.effectiveTier)
            assertNull(light.governorCap)
            assertNull(light.reason)
        }
    }

    @Test
    fun autoBatteryAndThermalModerateActIndependently() {
        val governor = PowerGovernor()

        val batteryWithModerateOff = governor.evaluate(
            TierProfile.ULTRA,
            autoBattery = true,
            PowerSnapshot(batteryPercent = 15, isCharging = false, thermalLevel = ThermalLevel.MODERATE),
            autoAdaptive = false,
        )
        assertEquals(TierProfile.BATTERY, batteryWithModerateOff.effectiveTier)
        assertEquals("Auto: battery 15%", batteryWithModerateOff.reason)

        val batteryWithModerateOn = governor.evaluate(
            TierProfile.ULTRA,
            autoBattery = true,
            PowerSnapshot(batteryPercent = 15, isCharging = false, thermalLevel = ThermalLevel.MODERATE),
            autoAdaptive = true,
        )
        assertEquals(TierProfile.BATTERY, batteryWithModerateOn.effectiveTier)
        assertEquals("Auto: battery 15%", batteryWithModerateOn.reason)

        val batteryReleasedModerateOn = governor.evaluate(
            TierProfile.ULTRA,
            autoBattery = true,
            PowerSnapshot(batteryPercent = 80, isCharging = false, thermalLevel = ThermalLevel.MODERATE),
            autoAdaptive = true,
        )
        assertEquals(TierProfile.BALANCED, batteryReleasedModerateOn.effectiveTier)
        assertEquals(PowerGovernor.REASON_THERMAL, batteryReleasedModerateOn.reason)

        val batteryReleasedModerateOff = governor.evaluate(
            TierProfile.ULTRA,
            autoBattery = true,
            PowerSnapshot(batteryPercent = 80, isCharging = false, thermalLevel = ThermalLevel.MODERATE),
            autoAdaptive = false,
        )
        assertEquals(TierProfile.ULTRA, batteryReleasedModerateOff.effectiveTier)
        assertNull(batteryReleasedModerateOff.governorCap)
        assertNull(batteryReleasedModerateOff.reason)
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
