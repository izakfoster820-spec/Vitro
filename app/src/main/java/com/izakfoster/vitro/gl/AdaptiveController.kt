package com.izakfoster.vitro.gl

import com.izakfoster.vitro.core.MonotonicClock
import com.izakfoster.vitro.core.MonotonicTime
import com.izakfoster.vitro.core.SystemClock
import com.izakfoster.vitro.pkg.model.MultiPathPackage
import com.izakfoster.vitro.pkg.model.RenderPathId
import com.izakfoster.vitro.signals.ThermalLevel

/**
 * Thermal adaptation state owned by [AdaptiveController].
 */
enum class ThermalAdaptiveState {
    INACTIVE,
    THERMAL_MODERATE_ACTIVE,
    THERMAL_COOLDOWN,
    THERMAL_VERIFYING,
}

/**
 * Completed measurement summary submitted to [AdaptiveController.onWindowSummary].
 *
 * Nullable identity fields are preserved defensively so summaries missing identity metadata
 * are rejected explicitly rather than treated as matching the active context.
 */
data class RuntimeHealthWindowSummary(
    val engineRole: EngineRole,
    val packageId: String?,
    val packageContentHash: String?,
    val activePath: RenderPathId?,
    val effectiveTier: TierProfile?,
    val contextKey: AdaptiveContextKey?,
    val windowStartNanos: Long,
    val windowEndNanos: Long,
    val classification: RuntimeHealthWindowClass,
    val sampleCount: Int = RuntimeHealthConstants.WINDOW_MIN_VALID_SAMPLES,
    val normalizedPerfRatio: Double = 1.0,
    val delayedFraction: Double = 0.0,
    val isPartial: Boolean = false,
    val isValid: Boolean = true,
)

/**
 * Reason why [AdaptiveController.onWindowSummary] rejected a summary without mutating state.
 */
enum class SummaryRejectionReason {
    NON_LIVE_ENGINE,
    PARTIAL_OR_INVALID_WINDOW,
    NO_ACTIVE_CONTEXT,
    PACKAGE_ID_MISMATCH,
    PACKAGE_CONTENT_HASH_MISMATCH,
    ACTIVE_PATH_MISMATCH,
    EFFECTIVE_TIER_MISMATCH,
    CONTEXT_KEY_MISMATCH,
    NON_POSITIVE_WINDOW_DURATION,
    BEFORE_CONTEXT_INVALIDATION,
}

sealed interface SummaryProcessResult {
    data class Accepted(val state: AdaptiveControllerState) : SummaryProcessResult
    data class Rejected(val reason: SummaryRejectionReason) : SummaryProcessResult
}

/**
 * Immutable snapshot of [AdaptiveController] state for inspection and deterministic testing.
 */
data class AdaptiveControllerState(
    val autoAdaptive: Boolean,
    val activeContext: ActiveAdaptiveContext?,
    val lastContextInvalidationNanos: Long,
    val thermalLevel: ThermalLevel,
    val thermalAdaptiveState: ThermalAdaptiveState,
    val cooldownEndNanos: Long?,
    val thermalVerifyHealthyCount: Int,
    val runtimeStickyKeys: Set<RuntimeStickyKey>,
    val activeDegradedStreakCount: Int,
    val batteryConstrained: Boolean,
    val technicalSafetyActive: Boolean,
)

/**
 * Pure JVM adaptive runtime policy controller and state owner.
 *
 * ## Responsibilities & Contract
 *
 * **Inputs owned and validated:**
 * - User policy flag `autoAdaptive` via [setAutoAdaptive].
 * - Active Live rendering context via [setActiveContext] and explicit invalidation via
 *   [invalidateContext].
 * - System signal snapshots (`thermalLevel`, `batteryConstrained`, `technicalSafetyActive`) via
 *   [updateSystemSignals] / [onThermalLevelChanged].
 * - Completed measurement window summaries via [onWindowSummary], validated against engine role,
 *   partial/validity flags, full active identity (`packageId`, `packageContentHash`, `activePath`,
 *   `effectiveTier`, `contextKey`), positive window duration, and context invalidation timestamp.
 *
 * **Outputs produced:**
 * - [RuntimeHealth] inputs via [currentRuntimeHealth].
 * - [SelectionResult] via [resolveSelection] (delegating Tier ceiling resolution and final
 *   Path selection to [SelectionPolicy]).
 * - Immutable [AdaptiveControllerState] snapshots via [snapshot] and [onWindowSummary].
 *
 * **State ownership (in-memory only, process lifetime):**
 * - `runtimeSticky` entries keyed by `(packageId, effectiveTier)` with no TTL and no disk
 *   persistence; accumulated ONLY when `autoAdaptive == true && activePath == RenderPathId.HIGH`.
 * - Per-context `degradedQueues` requiring 3 eligible `DEGRADED` windows within 300,000 ms TTL.
 * - Independent thermal cooldown (`60,000 ms`, lazily evaluated — no timers) and 3-window
 *   consecutive `HEALTHY` verification state (`windowStartNanos >= cooldownEndNanos`).
 * - Disabling `autoAdaptive` (`true -> false`) immediately clears all adaptive state
 *   (`runtimeSticky`, `degradedQueues`, thermal cooldown/verification, and pending adaptive status)
 *   without clearing unrelated `technicalSafetyActive`, `batteryConstrained`, or `thermalLevel`.
 *
 * **Clock assumptions:**
 * - Uses a single injected [MonotonicClock] domain (future Android host will supply
 *   `SystemClock.elapsedRealtimeNanos()` / `CLOCK_BOOTTIME`).
 * - All timestamp ordering comparisons use wrap-safe signed subtraction via [MonotonicTime].
 * - Never mixes wall-clock time, Choreographer timestamps, or periodic timers.
 *
 * **Future `WallpaperCoordinator` integration:**
 * - The coordinator should remain a thin host that pushes policy settings, active Live context,
 *   OS power/thermal signals, and completed Live window summaries into this controller, then
 *   applies the returned [SelectionResult] / [ResolvedRenderConfig].
 *
 * **Android responsibilities intentionally outside this controller:**
 * - `SystemClock.elapsedRealtimeNanos()` (`AndroidBoottimeClock`), `Choreographer`,
 *   `BroadcastReceiver`, `DataStore`/persistence wiring, `RenderThread`/EGL/`Renderer`
 *   execution, `GateCompileLatch`, `PendingPathMachine`, `CrashSentinel` I/O, `FrameWatchdog`,
 *   and `PackageStore` content hashing on `ioThread`.
 */
class AdaptiveController(
    private val clock: MonotonicClock = SystemClock,
) {
    private var autoAdaptive: Boolean = false
    private var activeContext: ActiveAdaptiveContext? = null
    private var lastContextInvalidationNanos: Long = clock.monotonicNanos()

    private var currentThermalLevel: ThermalLevel = ThermalLevel.NONE
    private var batteryConstrained: Boolean = false
    private var technicalSafetyActive: Boolean = false

    private var thermalAdaptiveState: ThermalAdaptiveState = ThermalAdaptiveState.INACTIVE
    private var hasCooldown: Boolean = false
    private var cooldownEndNanos: Long = 0L
    private var thermalVerifyHealthyCount: Int = 0
    private var lastNonDegradedStatus: RuntimeHealthStatus = RuntimeHealthStatus.UNKNOWN

    private data class DegradedStreakEntry(
        val contextKey: AdaptiveContextKey,
        val timestamps: ArrayDeque<Long> = ArrayDeque(),
    )

    private val runtimeSticky = LinkedHashMap<RuntimeStickyKey, AdaptiveContextKey>()
    private val degradedQueues = LinkedHashMap<RuntimeStickyKey, DegradedStreakEntry>()

    fun setAutoAdaptive(
        enabled: Boolean,
        nowNanos: Long = clock.monotonicNanos(),
    ) {
        if (enabled == autoAdaptive) return
        if (autoAdaptive && !enabled) {
            autoAdaptive = false
            clearAdaptiveState()
        } else {
            autoAdaptive = true
            if (isModerateOrHigher(currentThermalLevel)) {
                thermalAdaptiveState = ThermalAdaptiveState.THERMAL_MODERATE_ACTIVE
                hasCooldown = false
                cooldownEndNanos = 0L
                thermalVerifyHealthyCount = 0
            } else {
                advanceCooldownIfExpired(nowNanos)
            }
        }
    }

    fun setActiveContext(
        context: ActiveAdaptiveContext?,
        nowNanos: Long = clock.monotonicNanos(),
    ) {
        val previous = activeContext
        if (context == previous) return

        if (context != null) {
            runtimeSticky.entries.removeAll { (key, stored) ->
                !isEntryCompatibleWithContext(key, stored, context.contextKey)
            }
            degradedQueues.entries.removeAll { (key, entry) ->
                !isEntryCompatibleWithContext(key, entry.contextKey, context.contextKey)
            }
        }

        if (context?.contextKey != previous?.contextKey) {
            thermalVerifyHealthyCount = 0
            lastNonDegradedStatus = RuntimeHealthStatus.UNKNOWN
        }

        activeContext = context
        lastContextInvalidationNanos = nowNanos
    }

    fun invalidateContext(nowNanos: Long = clock.monotonicNanos()) {
        lastContextInvalidationNanos = nowNanos
        thermalVerifyHealthyCount = 0
    }

    /**
     * Explicit notification hook confirming that a physical display refresh transition does not
     * alter stable context identity or reset warmup, degraded streak, sticky, or thermal state.
     */
    fun onDisplayRefreshTransition() {
        // Intentionally preserves activeContext, lastContextInvalidationNanos, streaks, and sticky state.
    }

    fun onThermalLevelChanged(
        thermalLevel: ThermalLevel,
        nowNanos: Long = clock.monotonicNanos(),
    ) {
        updateSystemSignals(
            thermalLevel = thermalLevel,
            batteryConstrained = batteryConstrained,
            technicalSafetyActive = technicalSafetyActive,
            nowNanos = nowNanos,
        )
    }

    fun updateSystemSignals(
        thermalLevel: ThermalLevel,
        batteryConstrained: Boolean = this.batteryConstrained,
        technicalSafetyActive: Boolean = this.technicalSafetyActive,
        nowNanos: Long = clock.monotonicNanos(),
    ) {
        currentThermalLevel = thermalLevel
        this.batteryConstrained = batteryConstrained
        this.technicalSafetyActive = technicalSafetyActive

        if (!autoAdaptive) return

        if (isModerateOrHigher(thermalLevel)) {
            thermalAdaptiveState = ThermalAdaptiveState.THERMAL_MODERATE_ACTIVE
            hasCooldown = false
            cooldownEndNanos = 0L
            thermalVerifyHealthyCount = 0
        } else {
            when (thermalAdaptiveState) {
                ThermalAdaptiveState.THERMAL_MODERATE_ACTIVE -> {
                    startThermalCooldown(nowNanos)
                }
                ThermalAdaptiveState.THERMAL_COOLDOWN -> {
                    advanceCooldownIfExpired(nowNanos)
                }
                ThermalAdaptiveState.THERMAL_VERIFYING,
                ThermalAdaptiveState.INACTIVE,
                -> Unit
            }
        }
    }

    fun onWindowSummary(summary: RuntimeHealthWindowSummary): SummaryProcessResult {
        val rejection = validateSummary(summary)
        if (rejection != null) {
            return SummaryProcessResult.Rejected(rejection)
        }

        val ctx = checkNotNull(activeContext)
        if (!autoAdaptive) {
            return SummaryProcessResult.Accepted(buildSnapshot(summary.windowEndNanos))
        }

        if (summary.classification != RuntimeHealthWindowClass.DEGRADED) {
            lastNonDegradedStatus = when (summary.classification) {
                RuntimeHealthWindowClass.HEALTHY -> RuntimeHealthStatus.HEALTHY
                RuntimeHealthWindowClass.NEUTRAL -> RuntimeHealthStatus.NEUTRAL
                RuntimeHealthWindowClass.DEGRADED -> lastNonDegradedStatus
            }
        }

        // Runtime sticky accumulation is strictly limited to Auto Adaptive ON and active HIGH path.
        if (ctx.activePath == RenderPathId.HIGH) {
            updateDegradedStreak(
                key = RuntimeStickyKey(ctx.packageId, ctx.effectiveTier),
                contextKey = ctx.contextKey,
                classification = summary.classification,
                windowEndNanos = summary.windowEndNanos,
            )
        }

        updateThermalRecovery(
            classification = summary.classification,
            windowStartNanos = summary.windowStartNanos,
            windowEndNanos = summary.windowEndNanos,
        )

        return SummaryProcessResult.Accepted(buildSnapshot(summary.windowEndNanos))
    }

    fun currentRuntimeHealth(
        packageId: String,
        effectiveTier: TierProfile,
        nowNanos: Long = clock.monotonicNanos(),
    ): RuntimeHealth {
        advanceCooldownIfExpired(nowNanos)
        val key = RuntimeStickyKey(packageId, effectiveTier)
        val storedContextKey = runtimeSticky[key]
        val activeCtx = activeContext
        val stickyCompatible = storedContextKey != null &&
            (activeCtx == null || isEntryCompatibleWithContext(key, storedContextKey, activeCtx.contextKey))
        val sticky = autoAdaptive && stickyCompatible
        val thermalActive = autoAdaptive && thermalAdaptiveState != ThermalAdaptiveState.INACTIVE
        val status = if (sticky) RuntimeHealthStatus.DEGRADED else lastNonDegradedStatus
        return RuntimeHealth(
            thermalLevel = currentThermalLevel,
            batteryConstrained = batteryConstrained,
            technicalSafetyActive = technicalSafetyActive,
            status = status,
            runtimeDegradedSticky = sticky,
            thermalDegradedActive = thermalActive,
        )
    }

    fun resolveSelection(
        pkg: MultiPathPackage,
        selectedTier: TierProfile,
        preferredPath: PathPreference,
        autoBattery: Boolean,
        capabilities: DeviceCapabilities = DeviceCapabilities(),
        nowNanos: Long = clock.monotonicNanos(),
    ): SelectionResult {
        val policyFlags = PolicyFlags(autoBattery = autoBattery, autoAdaptive = autoAdaptive)
        val baseHealth = RuntimeHealth(
            thermalLevel = currentThermalLevel,
            batteryConstrained = batteryConstrained,
            technicalSafetyActive = technicalSafetyActive,
        )
        val effectiveTier = SelectionPolicy.resolveEffectiveTier(
            selectedTier = selectedTier,
            runtimeHealth = baseHealth,
            policyFlags = policyFlags,
        )
        val health = currentRuntimeHealth(pkg.id, effectiveTier, nowNanos)
        return SelectionPolicy.resolve(
            SelectionInput(
                pkg = pkg,
                selectedTier = selectedTier,
                preferredPath = preferredPath,
                capabilities = capabilities,
                runtimeHealth = health,
                policyFlags = policyFlags,
            ),
        )
    }

    fun snapshot(nowNanos: Long = clock.monotonicNanos()): AdaptiveControllerState {
        return buildSnapshot(nowNanos)
    }

    private fun validateSummary(summary: RuntimeHealthWindowSummary): SummaryRejectionReason? {
        if (summary.engineRole != EngineRole.LIVE) {
            return SummaryRejectionReason.NON_LIVE_ENGINE
        }
        if (summary.isPartial || !summary.isValid) {
            return SummaryRejectionReason.PARTIAL_OR_INVALID_WINDOW
        }
        val ctx = activeContext ?: return SummaryRejectionReason.NO_ACTIVE_CONTEXT
        if (summary.packageId == null || summary.packageId != ctx.packageId) {
            return SummaryRejectionReason.PACKAGE_ID_MISMATCH
        }
        if (summary.packageContentHash == null || summary.packageContentHash != ctx.packageContentHash) {
            return SummaryRejectionReason.PACKAGE_CONTENT_HASH_MISMATCH
        }
        if (summary.activePath == null || summary.activePath != ctx.activePath) {
            return SummaryRejectionReason.ACTIVE_PATH_MISMATCH
        }
        if (summary.effectiveTier == null || summary.effectiveTier != ctx.effectiveTier) {
            return SummaryRejectionReason.EFFECTIVE_TIER_MISMATCH
        }
        if (summary.contextKey == null || summary.contextKey != ctx.contextKey) {
            return SummaryRejectionReason.CONTEXT_KEY_MISMATCH
        }
        if (MonotonicTime.isAtOrBefore(summary.windowEndNanos, summary.windowStartNanos)) {
            return SummaryRejectionReason.NON_POSITIVE_WINDOW_DURATION
        }
        if (MonotonicTime.isBefore(summary.windowStartNanos, lastContextInvalidationNanos)) {
            return SummaryRejectionReason.BEFORE_CONTEXT_INVALIDATION
        }
        return null
    }

    private fun updateDegradedStreak(
        key: RuntimeStickyKey,
        contextKey: AdaptiveContextKey,
        classification: RuntimeHealthWindowClass,
        windowEndNanos: Long,
    ) {
        val existing = degradedQueues[key]
        val entry = if (existing == null || existing.contextKey != contextKey) {
            DegradedStreakEntry(contextKey).also { degradedQueues[key] = it }
        } else {
            existing
        }
        pruneExpiredDegradedEntries(entry.timestamps, windowEndNanos)

        when (classification) {
            RuntimeHealthWindowClass.DEGRADED -> {
                entry.timestamps.addLast(windowEndNanos)
                if (entry.timestamps.size >= RuntimeHealthConstants.DEGRADED_STREAK_REQUIRED) {
                    runtimeSticky[key] = contextKey
                }
            }
            RuntimeHealthWindowClass.HEALTHY -> {
                entry.timestamps.clear()
            }
            RuntimeHealthWindowClass.NEUTRAL -> {
                if (entry.timestamps.isNotEmpty()) {
                    entry.timestamps.removeFirst()
                }
            }
        }
    }

    private fun pruneExpiredDegradedEntries(
        queue: ArrayDeque<Long>,
        nowNanos: Long,
    ) {
        val ttlNanos = MonotonicTime.msToNanos(RuntimeHealthConstants.DEGRADED_STREAK_TTL_MS)
        while (queue.isNotEmpty() && MonotonicTime.isAtOrAfter(nowNanos, queue.first() + ttlNanos)) {
            queue.removeFirst()
        }
    }

    private fun updateThermalRecovery(
        classification: RuntimeHealthWindowClass,
        windowStartNanos: Long,
        windowEndNanos: Long,
    ) {
        if (thermalAdaptiveState != ThermalAdaptiveState.THERMAL_COOLDOWN &&
            thermalAdaptiveState != ThermalAdaptiveState.THERMAL_VERIFYING
        ) {
            return
        }

        if (classification == RuntimeHealthWindowClass.DEGRADED) {
            startThermalCooldown(windowEndNanos)
            return
        }

        val eligibleForVerification = !hasCooldown ||
            MonotonicTime.isAtOrAfter(windowStartNanos, cooldownEndNanos)

        if (!eligibleForVerification) {
            advanceCooldownIfExpired(windowEndNanos)
            return
        }

        if (thermalAdaptiveState == ThermalAdaptiveState.THERMAL_COOLDOWN) {
            thermalAdaptiveState = ThermalAdaptiveState.THERMAL_VERIFYING
        }

        when (classification) {
            RuntimeHealthWindowClass.HEALTHY -> {
                thermalVerifyHealthyCount++
                if (thermalVerifyHealthyCount >= RuntimeHealthConstants.THERMAL_VERIFY_REQUIRED_HEALTHY_WINDOWS) {
                    thermalAdaptiveState = ThermalAdaptiveState.INACTIVE
                    hasCooldown = false
                    cooldownEndNanos = 0L
                    thermalVerifyHealthyCount = 0
                }
            }
            RuntimeHealthWindowClass.NEUTRAL -> {
                thermalVerifyHealthyCount = 0
            }
            RuntimeHealthWindowClass.DEGRADED -> Unit
        }
    }

    private fun startThermalCooldown(fromNanos: Long) {
        thermalAdaptiveState = ThermalAdaptiveState.THERMAL_COOLDOWN
        cooldownEndNanos = fromNanos + MonotonicTime.msToNanos(RuntimeHealthConstants.THERMAL_COOLDOWN_MS)
        hasCooldown = true
        thermalVerifyHealthyCount = 0
    }

    private fun advanceCooldownIfExpired(nowNanos: Long) {
        if (autoAdaptive &&
            thermalAdaptiveState == ThermalAdaptiveState.THERMAL_COOLDOWN &&
            hasCooldown &&
            MonotonicTime.isAtOrAfter(nowNanos, cooldownEndNanos)
        ) {
            thermalAdaptiveState = ThermalAdaptiveState.THERMAL_VERIFYING
        }
    }

    private fun clearAdaptiveState() {
        runtimeSticky.clear()
        degradedQueues.clear()
        thermalAdaptiveState = ThermalAdaptiveState.INACTIVE
        hasCooldown = false
        cooldownEndNanos = 0L
        thermalVerifyHealthyCount = 0
        lastNonDegradedStatus = RuntimeHealthStatus.UNKNOWN
    }

    private fun buildSnapshot(nowNanos: Long): AdaptiveControllerState {
        advanceCooldownIfExpired(nowNanos)
        val activeStreakCount = activeContext?.let { ctx ->
            val key = RuntimeStickyKey(ctx.packageId, ctx.effectiveTier)
            val entry = degradedQueues[key]
            if (entry != null && isEntryCompatibleWithContext(key, entry.contextKey, ctx.contextKey)) {
                pruneExpiredDegradedEntries(entry.timestamps, nowNanos)
                entry.timestamps.size
            } else {
                0
            }
        } ?: 0

        return AdaptiveControllerState(
            autoAdaptive = autoAdaptive,
            activeContext = activeContext,
            lastContextInvalidationNanos = lastContextInvalidationNanos,
            thermalLevel = currentThermalLevel,
            thermalAdaptiveState = thermalAdaptiveState,
            cooldownEndNanos = if (hasCooldown) cooldownEndNanos else null,
            thermalVerifyHealthyCount = thermalVerifyHealthyCount,
            runtimeStickyKeys = runtimeSticky.keys.toSet(),
            activeDegradedStreakCount = activeStreakCount,
            batteryConstrained = batteryConstrained,
            technicalSafetyActive = technicalSafetyActive,
        )
    }

    private fun matchesDisplayAndGl(
        stored: AdaptiveContextKey,
        current: AdaptiveContextKey,
    ): Boolean =
        stored.glVendor == current.glVendor &&
            stored.glRenderer == current.glRenderer &&
            stored.glVersion == current.glVersion &&
            stored.shortEdgePx == current.shortEdgePx &&
            stored.longEdgePx == current.longEdgePx

    private fun isEntryCompatibleWithContext(
        key: RuntimeStickyKey,
        stored: AdaptiveContextKey,
        current: AdaptiveContextKey,
    ): Boolean {
        if (!matchesDisplayAndGl(stored, current)) return false
        if (key.packageId == current.packageId) {
            if (stored.packageContentHash != current.packageContentHash) return false
            if (key.effectiveTier == current.effectiveTier &&
                stored.effectiveTierFpsCap != current.effectiveTierFpsCap
            ) {
                return false
            }
        }
        return true
    }

    private fun isModerateOrHigher(level: ThermalLevel): Boolean =
        level == ThermalLevel.MODERATE ||
            level == ThermalLevel.SEVERE ||
            level == ThermalLevel.CRITICAL
}
