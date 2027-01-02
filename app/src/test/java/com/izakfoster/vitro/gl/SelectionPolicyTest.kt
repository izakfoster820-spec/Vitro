package com.izakfoster.vitro.gl

import com.izakfoster.vitro.pkg.model.MultiPathPackage
import com.izakfoster.vitro.pkg.model.QualityMode
import com.izakfoster.vitro.pkg.model.RenderPath
import com.izakfoster.vitro.pkg.model.RenderPathId
import com.izakfoster.vitro.pkg.model.SceneQuality
import com.izakfoster.vitro.signals.ThermalLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SelectionPolicyTest {

    private val schema2Pkg = MultiPathPackage(
        id = "schema2-spike",
        paths = linkedMapOf(
            RenderPathId.HIGH to RenderPath(
                id = RenderPathId.HIGH,
                shaderPath = "paths/high.frag",
                fragSource = "#version 300 es\nout vec4 fragColor;\nvoid main(){ fragColor = vec4(1.0); }\n",
                qualityMode = QualityMode.PATH_OWNED,
                defaultSceneQuality = SceneQuality.HIGH,
            ),
            RenderPathId.LITE to RenderPath(
                id = RenderPathId.LITE,
                shaderPath = "paths/lite.frag",
                fragSource = "#version 300 es\nout vec4 fragColor;\nvoid main(){ fragColor = vec4(0.5); }\n",
                qualityMode = QualityMode.PATH_OWNED,
                defaultSceneQuality = SceneQuality.LITE,
            ),
        ),
    )

    private val legacySchema1Pkg = MultiPathPackage(
        id = "aether-bloom",
        paths = mapOf(
            RenderPathId.DEFAULT to RenderPath(
                id = RenderPathId.DEFAULT,
                shaderPath = "scene.frag",
                fragSource = "#version 300 es\nout vec4 fragColor;\nvoid main(){ fragColor = vec4(0.2); }\n",
                qualityMode = QualityMode.TIER_LEGACY,
                defaultSceneQuality = TierProfile.BALANCED.uQuality,
            ),
        ),
    )

    @Test
    fun resolvesHighUnderSuitableConfigAndLiteUnderConstrainedConfigs() {
        val high = resolveOrFail(
            SelectionInput(
                pkg = schema2Pkg,
                selectedTier = TierProfile.ULTRA,
                preferredPath = PathPreference.AUTO,
            ),
        )
        assertEquals(RenderPathId.HIGH, high.selectedPath)
        assertEquals(TierProfile.ULTRA, high.effectiveTier)
        assertEquals(RenderCeilings.fromTier(TierProfile.ULTRA), high.ceilings)
        assertEquals(SceneQuality.HIGH, high.sceneQuality)
        assertNull(high.overrideReason)

        val batteryAuto = resolveOrFail(
            SelectionInput(
                pkg = schema2Pkg,
                selectedTier = TierProfile.BATTERY,
                preferredPath = PathPreference.AUTO,
            ),
        )
        assertEquals(RenderPathId.LITE, batteryAuto.selectedPath)
        assertEquals(TierProfile.BATTERY, batteryAuto.effectiveTier)
        assertEquals(SceneQuality.LITE, batteryAuto.sceneQuality)

        val softwareAuto = resolveOrFail(
            SelectionInput(
                pkg = schema2Pkg,
                selectedTier = TierProfile.BALANCED,
                preferredPath = PathPreference.AUTO,
                capabilities = DeviceCapabilities(isSoftwareRenderer = true),
            ),
        )
        assertEquals(RenderPathId.LITE, softwareAuto.selectedPath)
        assertEquals(TierProfile.BALANCED, softwareAuto.effectiveTier)
        assertEquals(SelectionOverrideReason.CONSTRAINED_DEVICE, softwareAuto.overrideReason)

        val manualLite = resolveOrFail(
            SelectionInput(
                pkg = schema2Pkg,
                selectedTier = TierProfile.ULTRA,
                preferredPath = PathPreference.LITE,
            ),
        )
        assertEquals(RenderPathId.LITE, manualLite.selectedPath)
        assertEquals(TierProfile.ULTRA, manualLite.effectiveTier)
        assertEquals(SceneQuality.LITE, manualLite.sceneQuality)
        assertNull(manualLite.overrideReason)
    }

    @Test
    fun technicalSafetyAndSevereThermalOverrideManualSelectionEvenWithAdaptiveOff() {
        val safety = resolveOrFail(
            SelectionInput(
                pkg = schema2Pkg,
                selectedTier = TierProfile.ULTRA,
                preferredPath = PathPreference.HIGH,
                runtimeHealth = RuntimeHealth(technicalSafetyActive = true),
                policyFlags = PolicyFlags(autoBattery = false, autoAdaptive = false),
            ),
        )
        assertEquals(TierProfile.BATTERY, safety.effectiveTier)
        assertEquals(RenderPathId.LITE, safety.selectedPath)
        assertEquals(SelectionOverrideReason.TECHNICAL_SAFETY, safety.overrideReason)

        for (level in listOf(ThermalLevel.SEVERE, ThermalLevel.CRITICAL)) {
            val thermal = resolveOrFail(
                SelectionInput(
                    pkg = schema2Pkg,
                    selectedTier = TierProfile.ULTRA,
                    preferredPath = PathPreference.HIGH,
                    runtimeHealth = RuntimeHealth(thermalLevel = level),
                    policyFlags = PolicyFlags(autoBattery = false, autoAdaptive = false),
                ),
            )
            assertEquals(TierProfile.BATTERY, thermal.effectiveTier)
            assertEquals(RenderPathId.LITE, thermal.selectedPath)
            assertEquals(SelectionOverrideReason.THERMAL_SEVERE, thermal.overrideReason)
        }
    }

    @Test
    fun autoBatteryCapsTierOnlyWithoutChangingSelectedPathEvenWhenAdaptiveOff() {
        // Explicit HIGH stays HIGH while Tier ceilings cap to BATTERY
        val explicitHigh = resolveOrFail(
            SelectionInput(
                pkg = schema2Pkg,
                selectedTier = TierProfile.ULTRA,
                preferredPath = PathPreference.HIGH,
                runtimeHealth = RuntimeHealth(batteryConstrained = true),
                policyFlags = PolicyFlags(autoBattery = true, autoAdaptive = false),
            ),
        )
        assertEquals(TierProfile.BATTERY, explicitHigh.effectiveTier)
        assertEquals(RenderCeilings.fromTier(TierProfile.BATTERY), explicitHigh.ceilings)
        assertEquals(RenderPathId.HIGH, explicitHigh.selectedPath)
        assertEquals(SceneQuality.HIGH, explicitHigh.sceneQuality)
        assertEquals(SelectionOverrideReason.AUTO_BATTERY_TIER_CAP, explicitHigh.overrideReason)

        // AUTO with selectedTier = BALANCED must also stay HIGH (Auto Battery must not flip Path)
        val autoBalanced = resolveOrFail(
            SelectionInput(
                pkg = schema2Pkg,
                selectedTier = TierProfile.BALANCED,
                preferredPath = PathPreference.AUTO,
                runtimeHealth = RuntimeHealth(batteryConstrained = true),
                policyFlags = PolicyFlags(autoBattery = true, autoAdaptive = false),
            ),
        )
        assertEquals(TierProfile.BATTERY, autoBalanced.effectiveTier)
        assertEquals(RenderPathId.HIGH, autoBalanced.selectedPath)
        assertEquals(SceneQuality.HIGH, autoBalanced.sceneQuality)
        assertEquals(SelectionOverrideReason.AUTO_BATTERY_TIER_CAP, autoBalanced.overrideReason)
    }

    @Test
    fun thermalModerateActsOnlyWhenAutoAdaptiveOnAndLightNeverAdapts() {
        val modOff = resolveOrFail(
            SelectionInput(
                pkg = schema2Pkg,
                selectedTier = TierProfile.ULTRA,
                preferredPath = PathPreference.HIGH,
                runtimeHealth = RuntimeHealth(thermalLevel = ThermalLevel.MODERATE),
                policyFlags = PolicyFlags(autoBattery = false, autoAdaptive = false),
            ),
        )
        assertEquals(TierProfile.ULTRA, modOff.effectiveTier)
        assertEquals(RenderPathId.HIGH, modOff.selectedPath)
        assertNull(modOff.overrideReason)

        val modOn = resolveOrFail(
            SelectionInput(
                pkg = schema2Pkg,
                selectedTier = TierProfile.ULTRA,
                preferredPath = PathPreference.HIGH,
                runtimeHealth = RuntimeHealth(thermalLevel = ThermalLevel.MODERATE),
                policyFlags = PolicyFlags(autoBattery = false, autoAdaptive = true),
            ),
        )
        assertEquals(TierProfile.BALANCED, modOn.effectiveTier)
        assertEquals(RenderPathId.LITE, modOn.selectedPath)
        assertEquals(SelectionOverrideReason.THERMAL_MODERATE_ADAPTIVE, modOn.overrideReason)

        val lightOn = resolveOrFail(
            SelectionInput(
                pkg = schema2Pkg,
                selectedTier = TierProfile.ULTRA,
                preferredPath = PathPreference.HIGH,
                runtimeHealth = RuntimeHealth(thermalLevel = ThermalLevel.LIGHT),
                policyFlags = PolicyFlags(autoBattery = false, autoAdaptive = true),
            ),
        )
        assertEquals(TierProfile.ULTRA, lightOn.effectiveTier)
        assertEquals(RenderPathId.HIGH, lightOn.selectedPath)
        assertNull(lightOn.overrideReason)
    }

    @Test
    fun schema2EliminatesDoubleDegradationWhileSchema1PreservesLegacyQuality() {
        // HIGH path quality stays HIGH across all Tiers (no second reduction by Tier uQuality)
        for (tier in TierProfile.entries) {
            val resolvedHigh = resolveOrFail(
                SelectionInput(pkg = schema2Pkg, selectedTier = tier, preferredPath = PathPreference.HIGH),
            )
            assertEquals(RenderPathId.HIGH, resolvedHigh.selectedPath)
            assertEquals(SceneQuality.HIGH, resolvedHigh.sceneQuality)
            assertEquals(RenderCeilings.fromTier(tier), resolvedHigh.ceilings)
        }

        // LITE path quality stays LITE across all Tiers (never double-degraded below 0 or bumped by ULTRA)
        for (tier in TierProfile.entries) {
            val resolvedLite = resolveOrFail(
                SelectionInput(pkg = schema2Pkg, selectedTier = tier, preferredPath = PathPreference.LITE),
            )
            assertEquals(RenderPathId.LITE, resolvedLite.selectedPath)
            assertEquals(SceneQuality.LITE, resolvedLite.sceneQuality)
            assertEquals(RenderCeilings.fromTier(tier), resolvedLite.ceilings)
        }

        // Legacy Schema 1 adapted package keeps exact tier uQuality mapping
        for (tier in TierProfile.entries) {
            val legacy = resolveOrFail(
                SelectionInput(pkg = legacySchema1Pkg, selectedTier = tier, preferredPath = PathPreference.HIGH),
            )
            assertEquals(RenderPathId.DEFAULT, legacy.selectedPath)
            assertEquals(tier.uQuality, legacy.sceneQuality)
            assertNull(legacy.overrideReason)
        }
    }

    @Test
    fun rejectsImpossibleDeviceAndPackageCombinationsExplicitly() {
        val noEs3 = SelectionPolicy.resolve(
            SelectionInput(
                pkg = schema2Pkg,
                selectedTier = TierProfile.BALANCED,
                capabilities = DeviceCapabilities(supportsGlEs30 = false),
            ),
        )
        assertEquals(SelectionRejectionReason.UNSUPPORTED_DEVICE, (noEs3 as SelectionResult.Rejected).reason)

        val zeroTex = SelectionPolicy.resolve(
            SelectionInput(
                pkg = schema2Pkg,
                selectedTier = TierProfile.BALANCED,
                capabilities = DeviceCapabilities(maxTextureSize = 0),
            ),
        )
        assertEquals(SelectionRejectionReason.UNSUPPORTED_DEVICE, (zeroTex as SelectionResult.Rejected).reason)

        val emptyPaths = SelectionPolicy.resolve(
            SelectionInput(
                pkg = MultiPathPackage(id = "empty", paths = emptyMap()),
                selectedTier = TierProfile.BALANCED,
            ),
        )
        assertEquals(SelectionRejectionReason.NO_AVAILABLE_PATHS, (emptyPaths as SelectionResult.Rejected).reason)

        val blankShader = SelectionPolicy.resolve(
            SelectionInput(
                pkg = MultiPathPackage(
                    id = "blank",
                    paths = mapOf(
                        RenderPathId.LITE to RenderPath(
                            id = RenderPathId.LITE,
                            shaderPath = "paths/lite.frag",
                            fragSource = "   \n ",
                            qualityMode = QualityMode.PATH_OWNED,
                            defaultSceneQuality = SceneQuality.LITE,
                        ),
                    ),
                ),
                selectedTier = TierProfile.BALANCED,
            ),
        )
        assertEquals(SelectionRejectionReason.INVALID_PATH_SHADER, (blankShader as SelectionResult.Rejected).reason)
    }

    @Test
    fun producesDeterministicOutputForEquivalentInputs() {
        val input = SelectionInput(
            pkg = schema2Pkg,
            selectedTier = TierProfile.BALANCED,
            preferredPath = PathPreference.AUTO,
            capabilities = DeviceCapabilities(maxTextureSize = 4096),
            runtimeHealth = RuntimeHealth(thermalLevel = ThermalLevel.LIGHT),
            policyFlags = PolicyFlags(autoBattery = true, autoAdaptive = true),
        )
        val first = resolveOrFail(input)
        val second = resolveOrFail(input.copy())
        assertEquals(first, second)
    }

    @Test
    fun exhaustivePreferenceHealthThermalBatteryAdaptiveMatrix() {
        val statusCases = listOf(
            Triple(RuntimeHealthStatus.UNKNOWN, false, false),
            Triple(RuntimeHealthStatus.HEALTHY, false, false),
            Triple(RuntimeHealthStatus.NEUTRAL, false, false),
            Triple(RuntimeHealthStatus.DEGRADED, false, false),
            Triple(RuntimeHealthStatus.HEALTHY, true, false),  // runtimeSticky remains active
            Triple(RuntimeHealthStatus.HEALTHY, false, true),  // thermal cooldown/verification active
            Triple(RuntimeHealthStatus.HEALTHY, true, true),   // mixed runtimeSticky + thermal active
        )

        var combinationsChecked = 0
        for (pref in PathPreference.entries) {
            for (tier in TierProfile.entries) {
                for ((status, sticky, thermalActive) in statusCases) {
                    for (thermal in ThermalLevel.entries) {
                        for (autoBattery in listOf(false, true)) {
                            for (batteryConstrained in listOf(false, true)) {
                                for (autoAdaptive in listOf(false, true)) {
                                    for (safety in listOf(false, true)) {
                                        val input = SelectionInput(
                                            pkg = schema2Pkg,
                                            selectedTier = tier,
                                            preferredPath = pref,
                                            runtimeHealth = RuntimeHealth(
                                                thermalLevel = thermal,
                                                batteryConstrained = batteryConstrained,
                                                technicalSafetyActive = safety,
                                                status = status,
                                                runtimeDegradedSticky = sticky,
                                                thermalDegradedActive = thermalActive,
                                            ),
                                            policyFlags = PolicyFlags(
                                                autoBattery = autoBattery,
                                                autoAdaptive = autoAdaptive,
                                            ),
                                        )
                                        val resolved = resolveOrFail(input)
                                        combinationsChecked++

                                        val severe = thermal == ThermalLevel.SEVERE || thermal == ThermalLevel.CRITICAL
                                        val mandatoryOverride = safety || severe
                                        val moderateAdaptive = autoAdaptive && thermal == ThermalLevel.MODERATE
                                        val runtimeAdaptive = autoAdaptive && (status == RuntimeHealthStatus.DEGRADED || sticky)
                                        val thermalCooldownAdaptive = autoAdaptive && thermalActive
                                        val batteryCap = autoBattery && batteryConstrained

                                        // Expected Tier ceiling (strictly orthogonal to Path)
                                        val expectedTier = when {
                                            mandatoryOverride || batteryCap -> TierProfile.BATTERY
                                            moderateAdaptive -> when (tier) {
                                                TierProfile.ULTRA -> TierProfile.BALANCED
                                                TierProfile.BALANCED, TierProfile.BATTERY -> TierProfile.BATTERY
                                            }
                                            else -> tier
                                        }
                                        assertEquals("Tier mismatch for $input", expectedTier, resolved.effectiveTier)

                                        // Expected Path
                                        val expectedPath = when {
                                            mandatoryOverride -> RenderPathId.LITE
                                            pref == PathPreference.LITE -> RenderPathId.LITE
                                            pref == PathPreference.HIGH ->
                                                if (moderateAdaptive || runtimeAdaptive || thermalCooldownAdaptive) {
                                                    RenderPathId.LITE
                                                } else {
                                                    RenderPathId.HIGH
                                                }
                                            else -> // AUTO evaluates initial Path against selectedTier, NOT effectiveTier
                                                if (tier == TierProfile.BATTERY || moderateAdaptive || runtimeAdaptive || thermalCooldownAdaptive) {
                                                    RenderPathId.LITE
                                                } else {
                                                    RenderPathId.HIGH
                                                }
                                        }
                                        assertEquals("Path mismatch for $input", expectedPath, resolved.selectedPath)

                                        // Priority invariant: safety > severe > battery > moderate > runtime > thermalCooldown > null
                                        if (safety) {
                                            assertEquals(SelectionOverrideReason.TECHNICAL_SAFETY, resolved.overrideReason)
                                        } else if (severe) {
                                            assertEquals(SelectionOverrideReason.THERMAL_SEVERE, resolved.overrideReason)
                                        }
                                        if (pref == PathPreference.LITE) {
                                            assertEquals("LITE must never promote to HIGH for $input", RenderPathId.LITE, resolved.selectedPath)
                                        }
                                        if (thermal == ThermalLevel.LIGHT && !mandatoryOverride && !batteryCap && !runtimeAdaptive && !thermalCooldownAdaptive) {
                                            assertEquals("LIGHT must not alter Tier for $input", tier, resolved.effectiveTier)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        assertEquals(3 * 3 * 7 * 5 * 2 * 2 * 2 * 2, combinationsChecked)
    }

    @Test
    fun highAutoAdaptiveAndMixedDegradationBehaveDeterministically() {
        // HIGH + autoAdaptive OFF stays HIGH even with DEGRADED, sticky, thermalActive, and MODERATE.
        val highLocked = resolveOrFail(
            SelectionInput(
                pkg = schema2Pkg,
                selectedTier = TierProfile.ULTRA,
                preferredPath = PathPreference.HIGH,
                runtimeHealth = RuntimeHealth(
                    thermalLevel = ThermalLevel.MODERATE,
                    batteryConstrained = true,
                    status = RuntimeHealthStatus.DEGRADED,
                    runtimeDegradedSticky = true,
                    thermalDegradedActive = true,
                ),
                policyFlags = PolicyFlags(autoBattery = true, autoAdaptive = false),
            ),
        )
        assertEquals(TierProfile.BATTERY, highLocked.effectiveTier)
        assertEquals(RenderPathId.HIGH, highLocked.selectedPath)
        assertEquals(SelectionOverrideReason.AUTO_BATTERY_TIER_CAP, highLocked.overrideReason)

        // Mixed runtime sticky + thermal recovered (thermalLevel = NONE, thermalDegradedActive = false) stays LITE.
        val mixedAfterThermalRecovery = resolveOrFail(
            SelectionInput(
                pkg = schema2Pkg,
                selectedTier = TierProfile.ULTRA,
                preferredPath = PathPreference.HIGH,
                runtimeHealth = RuntimeHealth(
                    thermalLevel = ThermalLevel.NONE,
                    status = RuntimeHealthStatus.HEALTHY,
                    runtimeDegradedSticky = true,
                    thermalDegradedActive = false,
                ),
                policyFlags = PolicyFlags(autoBattery = false, autoAdaptive = true),
            ),
        )
        assertEquals(TierProfile.ULTRA, mixedAfterThermalRecovery.effectiveTier)
        assertEquals(RenderPathId.LITE, mixedAfterThermalRecovery.selectedPath)
        assertEquals(SelectionOverrideReason.RUNTIME_HEALTH_ADAPTIVE, mixedAfterThermalRecovery.overrideReason)

        // LITE never promotes to HIGH even when healthy and Auto Adaptive ON/OFF.
        for (adaptive in listOf(false, true)) {
            val liteFixed = resolveOrFail(
                SelectionInput(
                    pkg = schema2Pkg,
                    selectedTier = TierProfile.ULTRA,
                    preferredPath = PathPreference.LITE,
                    runtimeHealth = RuntimeHealth(
                        thermalLevel = ThermalLevel.NONE,
                        status = RuntimeHealthStatus.HEALTHY,
                    ),
                    policyFlags = PolicyFlags(autoBattery = false, autoAdaptive = adaptive),
                ),
            )
            assertEquals(RenderPathId.LITE, liteFixed.selectedPath)
            assertEquals(TierProfile.ULTRA, liteFixed.effectiveTier)
            assertNull(liteFixed.overrideReason)
        }
    }

    private fun resolveOrFail(input: SelectionInput): ResolvedRenderConfig {
        val res = SelectionPolicy.resolve(input)
        assertTrue("Expected Resolved, got $res", res is SelectionResult.Resolved)
        return (res as SelectionResult.Resolved).config
    }
}
