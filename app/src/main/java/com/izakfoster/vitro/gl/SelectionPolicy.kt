package com.izakfoster.vitro.gl

import com.izakfoster.vitro.pkg.model.LoadedPackage
import com.izakfoster.vitro.pkg.model.MultiPathPackage
import com.izakfoster.vitro.pkg.model.QualityMode
import com.izakfoster.vitro.pkg.model.RenderPathId
import com.izakfoster.vitro.signals.ThermalLevel

/**
 * Pure JVM device capabilities consumed by [SelectionPolicy].
 *
 * Excludes GPU pass timings and Studio Preview measurements (diagnostic only).
 */
data class DeviceCapabilities(
    val supportsGlEs30: Boolean = true,
    val supportsHdr: Boolean = true,
    val maxTextureSize: Int = 4096,
    val isSoftwareRenderer: Boolean = false,
)

enum class PathPreference {
    AUTO,
    HIGH,
    LITE,
}

data class PolicyFlags(
    val autoBattery: Boolean = true,
    val autoAdaptive: Boolean = false,
)

data class RuntimeHealth(
    val thermalLevel: ThermalLevel = ThermalLevel.NONE,
    val batteryConstrained: Boolean = false,
    val technicalSafetyActive: Boolean = false,
)

data class SelectionInput(
    val pkg: MultiPathPackage,
    val selectedTier: TierProfile,
    val preferredPath: PathPreference = PathPreference.AUTO,
    val capabilities: DeviceCapabilities = DeviceCapabilities(),
    val runtimeHealth: RuntimeHealth = RuntimeHealth(),
    val policyFlags: PolicyFlags = PolicyFlags(),
)

enum class SelectionRejectionReason {
    UNSUPPORTED_DEVICE,
    NO_AVAILABLE_PATHS,
    INVALID_PATH_SHADER,
}

sealed interface SelectionResult {
    data class Resolved(val config: ResolvedRenderConfig) : SelectionResult
    data class Rejected(
        val reason: SelectionRejectionReason,
        val message: String,
    ) : SelectionResult
}

/**
 * Pure JVM selection policy combining device capabilities, requested [TierProfile],
 * available package paths, runtime health, and policy flags into one immutable
 * [ResolvedRenderConfig].
 *
 * Binding rules enforced:
 * 1. Technical safety and thermal `SEVERE`/`CRITICAL` override manual selection.
 * 2. Auto Battery caps the maximum permitted Tier only (even when `autoAdaptive` is OFF)
 *    and never changes the selected Path.
 * 3. Thermal `MODERATE` influences adaptation only when `autoAdaptive` is ON.
 * 4. Thermal `LIGHT` never triggers adaptation.
 *
 * GPU pass milliseconds and Studio Preview measurements are intentionally not inputs.
 */
object SelectionPolicy {

    fun resolve(input: SelectionInput): SelectionResult {
        if (!input.capabilities.supportsGlEs30 || input.capabilities.maxTextureSize <= 0) {
            return SelectionResult.Rejected(
                reason = SelectionRejectionReason.UNSUPPORTED_DEVICE,
                message = "Device does not meet minimum OpenGL ES 3.0 / texture size requirements.",
            )
        }
        if (input.pkg.paths.isEmpty()) {
            return SelectionResult.Rejected(
                reason = SelectionRejectionReason.NO_AVAILABLE_PATHS,
                message = "Package '${input.pkg.id}' provides no rendering paths.",
            )
        }
        val validPaths = input.pkg.paths.filterValues { it.fragSource.isNotBlank() }
        if (validPaths.isEmpty()) {
            return SelectionResult.Rejected(
                reason = SelectionRejectionReason.INVALID_PATH_SHADER,
                message = "Package '${input.pkg.id}' contains no non-empty shader source.",
            )
        }

        // 1. Resolve effective Tier (resource ceilings only).
        val severeThermal = input.runtimeHealth.thermalLevel == ThermalLevel.SEVERE ||
            input.runtimeHealth.thermalLevel == ThermalLevel.CRITICAL
        val safetyOverride = input.runtimeHealth.technicalSafetyActive || severeThermal
        val autoBatteryCap = input.policyFlags.autoBattery && input.runtimeHealth.batteryConstrained
        val moderateThermalAdaptive = input.policyFlags.autoAdaptive &&
            input.runtimeHealth.thermalLevel == ThermalLevel.MODERATE

        val safetyTierCap: TierProfile? = if (safetyOverride) TierProfile.BATTERY else null
        val batteryTierCap: TierProfile? = if (autoBatteryCap) TierProfile.BATTERY else null
        val moderateTierCap: TierProfile? = if (moderateThermalAdaptive) {
            stepDownOneTier(input.selectedTier)
        } else {
            null
        }

        val lowestCap = listOfNotNull(safetyTierCap, batteryTierCap, moderateTierCap).minOrNull()
        val effectiveTier = if (lowestCap != null) minOf(input.selectedTier, lowestCap) else input.selectedTier

        // 2. Resolve Path (Auto Battery must NEVER change the selected Path).
        var pathUnavailable = false
        var pathAdaptedByModerateThermal = false
        var pathAdaptedBySoftwareRenderer = false

        val chosenPath = if (validPaths.size == 1) {
            val sole = validPaths.values.first()
            if ((input.preferredPath == PathPreference.HIGH && sole.id != RenderPathId.HIGH && sole.id != RenderPathId.DEFAULT) ||
                (input.preferredPath == PathPreference.LITE && sole.id != RenderPathId.LITE && sole.id != RenderPathId.DEFAULT)
            ) {
                pathUnavailable = true
            }
            sole
        } else {
            if (safetyOverride) {
                validPaths[RenderPathId.LITE] ?: validPaths.values.first()
            } else {
                when (input.preferredPath) {
                    PathPreference.LITE -> {
                        validPaths[RenderPathId.LITE] ?: run {
                            pathUnavailable = true
                            validPaths.values.first()
                        }
                    }

                    PathPreference.HIGH -> {
                        if (moderateThermalAdaptive && validPaths.containsKey(RenderPathId.LITE)) {
                            pathAdaptedByModerateThermal = true
                            validPaths.getValue(RenderPathId.LITE)
                        } else {
                            validPaths[RenderPathId.HIGH] ?: run {
                                pathUnavailable = true
                                validPaths.values.first()
                            }
                        }
                    }

                    PathPreference.AUTO -> {
                        // Intentionally inspect input.selectedTier (NOT effectiveTier) so Auto Battery
                        // capping effectiveTier to BATTERY never flips AUTO from HIGH to LITE.
                        val softwarePrefersLite = input.capabilities.isSoftwareRenderer
                        val tierPrefersLite = input.selectedTier == TierProfile.BATTERY
                        val preferLite = softwarePrefersLite || moderateThermalAdaptive || tierPrefersLite
                        if (preferLite && validPaths.containsKey(RenderPathId.LITE)) {
                            if (moderateThermalAdaptive && !softwarePrefersLite && !tierPrefersLite) {
                                pathAdaptedByModerateThermal = true
                            } else if (softwarePrefersLite && !tierPrefersLite) {
                                pathAdaptedBySoftwareRenderer = true
                            }
                            validPaths.getValue(RenderPathId.LITE)
                        } else {
                            validPaths[RenderPathId.HIGH]
                                ?: validPaths[RenderPathId.LITE]
                                ?: validPaths.values.first()
                        }
                    }
                }
            }
        }

        // 3. Resolve final sceneQuality exactly once (no double degradation for PATH_OWNED).
        val sceneQuality = when (chosenPath.qualityMode) {
            QualityMode.TIER_LEGACY -> effectiveTier.uQuality
            QualityMode.PATH_OWNED -> chosenPath.defaultSceneQuality
        }

        val overrideReason = when {
            input.runtimeHealth.technicalSafetyActive -> SelectionOverrideReason.TECHNICAL_SAFETY
            severeThermal -> SelectionOverrideReason.THERMAL_SEVERE
            batteryTierCap != null &&
                effectiveTier < input.selectedTier &&
                (moderateTierCap == null || batteryTierCap <= moderateTierCap) ->
                SelectionOverrideReason.AUTO_BATTERY_TIER_CAP
            moderateThermalAdaptive && (effectiveTier < input.selectedTier || pathAdaptedByModerateThermal) ->
                SelectionOverrideReason.THERMAL_MODERATE_ADAPTIVE
            pathAdaptedBySoftwareRenderer -> SelectionOverrideReason.CONSTRAINED_DEVICE
            pathUnavailable -> SelectionOverrideReason.REQUESTED_PATH_UNAVAILABLE
            else -> null
        }

        val loadedPackage = LoadedPackage(
            id = input.pkg.id,
            fragSource = chosenPath.fragSource,
            textures = input.pkg.textures,
            post = input.pkg.post,
        )

        return SelectionResult.Resolved(
            ResolvedRenderConfig(
                packageId = input.pkg.id,
                selectedPath = chosenPath.id,
                effectiveTier = effectiveTier,
                ceilings = RenderCeilings.fromTier(effectiveTier),
                sceneQuality = sceneQuality,
                loadedPackage = loadedPackage,
                overrideReason = overrideReason,
            ),
        )
    }

    private fun stepDownOneTier(tier: TierProfile): TierProfile = when (tier) {
        TierProfile.ULTRA -> TierProfile.BALANCED
        TierProfile.BALANCED -> TierProfile.BATTERY
        TierProfile.BATTERY -> TierProfile.BATTERY
    }
}
