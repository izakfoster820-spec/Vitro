package com.izakfoster.vitro.gl

import com.izakfoster.vitro.core.MonotonicClock
import com.izakfoster.vitro.core.MonotonicTime
import com.izakfoster.vitro.pkg.model.MultiPathPackage
import com.izakfoster.vitro.pkg.model.QualityMode
import com.izakfoster.vitro.pkg.model.RenderPath
import com.izakfoster.vitro.pkg.model.RenderPathId
import com.izakfoster.vitro.pkg.model.SceneQuality
import com.izakfoster.vitro.signals.PowerGovernor
import com.izakfoster.vitro.signals.PowerSnapshot
import com.izakfoster.vitro.signals.ThermalLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AdaptiveControllerTest {

    private class FakeMonotonicClock(var nanos: Long = 100_000_000_000L) : MonotonicClock {
        override fun monotonicNanos(): Long = nanos
        fun advanceMs(ms: Long) {
            nanos += MonotonicTime.msToNanos(ms)
        }
    }

    private val schema2Pkg = MultiPathPackage(
        id = "pkg-alpha",
        paths = linkedMapOf(
            RenderPathId.HIGH to RenderPath(
                id = RenderPathId.HIGH,
                shaderPath = "paths/high.frag",
                fragSource = "#version 300 es\nout vec4 c;\nvoid main(){c=vec4(1.0);}\n",
                qualityMode = QualityMode.PATH_OWNED,
                defaultSceneQuality = SceneQuality.HIGH,
            ),
            RenderPathId.LITE to RenderPath(
                id = RenderPathId.LITE,
                shaderPath = "paths/lite.frag",
                fragSource = "#version 300 es\nout vec4 c;\nvoid main(){c=vec4(0.5);}\n",
                qualityMode = QualityMode.PATH_OWNED,
                defaultSceneQuality = SceneQuality.LITE,
            ),
        ),
    )

    private fun makeContext(
        packageId: String = "pkg-alpha",
        hash: String = "a".repeat(64),
        path: RenderPathId = RenderPathId.HIGH,
        tier: TierProfile = TierProfile.ULTRA,
        width: Int = 1080,
        height: Int = 2400,
        glVendor: String = "Qualcomm",
        glRenderer: String = "Adreno",
        glVersion: String = "OpenGL ES 3.2",
        fpsCap: Int = tier.fpsCap,
    ): ActiveAdaptiveContext {
        val key = AdaptiveContextKey.create(
            packageId = packageId,
            packageContentHash = hash,
            glVendor = glVendor,
            glRenderer = glRenderer,
            glVersion = glVersion,
            effectiveTier = tier,
            effectiveTierFpsCap = fpsCap,
            widthPx = width,
            heightPx = height,
        )
        return ActiveAdaptiveContext(
            packageId = packageId,
            packageContentHash = hash,
            activePath = path,
            effectiveTier = tier,
            contextKey = key,
        )
    }

    private fun makeSummary(
        ctx: ActiveAdaptiveContext,
        startNanos: Long,
        durationMs: Long = 5_000L,
        classification: RuntimeHealthWindowClass,
        engineRole: EngineRole = EngineRole.LIVE,
        packageId: String? = ctx.packageId,
        hash: String? = ctx.packageContentHash,
        activePath: RenderPathId? = ctx.activePath,
        effectiveTier: TierProfile? = ctx.effectiveTier,
        contextKey: AdaptiveContextKey? = ctx.contextKey,
        isPartial: Boolean = false,
        isValid: Boolean = true,
    ): RuntimeHealthWindowSummary = RuntimeHealthWindowSummary(
        engineRole = engineRole,
        packageId = packageId,
        packageContentHash = hash,
        activePath = activePath,
        effectiveTier = effectiveTier,
        contextKey = contextKey,
        windowStartNanos = startNanos,
        windowEndNanos = startNanos + MonotonicTime.msToNanos(durationMs),
        classification = classification,
        isPartial = isPartial,
        isValid = isValid,
    )

    @Test
    fun degradedStreakRequiresThreeWindowsRespectsHealthyResetNeutralDecrementAndTtl() {
        val clock = FakeMonotonicClock()
        val ctx = makeContext()
        val controller = AdaptiveController(clock)
        controller.setAutoAdaptive(true, clock.nanos)
        controller.setActiveContext(ctx, clock.nanos)

        val t0 = clock.nanos
        // Window 1 DEGRADED -> streak = 1, still HIGH.
        assertTrue(controller.onWindowSummary(makeSummary(ctx, t0, classification = RuntimeHealthWindowClass.DEGRADED)) is SummaryProcessResult.Accepted)
        assertEquals(1, controller.snapshot(t0 + MonotonicTime.msToNanos(5_000L)).activeDegradedStreakCount)
        assertFalse(controller.currentRuntimeHealth(ctx.packageId, ctx.effectiveTier, clock.nanos).runtimeDegradedSticky)

        // NEUTRAL decrements streak by 1 (to 0), never below 0.
        assertTrue(controller.onWindowSummary(makeSummary(ctx, t0 + MonotonicTime.msToNanos(5_000L), classification = RuntimeHealthWindowClass.NEUTRAL)) is SummaryProcessResult.Accepted)
        assertEquals(0, controller.snapshot(t0 + MonotonicTime.msToNanos(10_000L)).activeDegradedStreakCount)
        assertTrue(controller.onWindowSummary(makeSummary(ctx, t0 + MonotonicTime.msToNanos(10_000L), classification = RuntimeHealthWindowClass.NEUTRAL)) is SummaryProcessResult.Accepted)
        assertEquals(0, controller.snapshot(t0 + MonotonicTime.msToNanos(15_000L)).activeDegradedStreakCount)

        // 2 DEGRADED then HEALTHY resets streak immediately.
        val tA = t0 + MonotonicTime.msToNanos(20_000L)
        controller.onWindowSummary(makeSummary(ctx, tA, classification = RuntimeHealthWindowClass.DEGRADED))
        controller.onWindowSummary(makeSummary(ctx, tA + MonotonicTime.msToNanos(5_000L), classification = RuntimeHealthWindowClass.DEGRADED))
        assertEquals(2, controller.snapshot(tA + MonotonicTime.msToNanos(10_000L)).activeDegradedStreakCount)
        controller.onWindowSummary(makeSummary(ctx, tA + MonotonicTime.msToNanos(10_000L), classification = RuntimeHealthWindowClass.HEALTHY))
        assertEquals(0, controller.snapshot(tA + MonotonicTime.msToNanos(15_000L)).activeDegradedStreakCount)

        // TTL boundary: entry expires at exactly 300,000 ms, stays alive at 299,999 ms.
        val d1Start = tA + MonotonicTime.msToNanos(20_000L)
        val d1End = d1Start + MonotonicTime.msToNanos(5_000L)
        controller.onWindowSummary(makeSummary(ctx, d1Start, classification = RuntimeHealthWindowClass.DEGRADED))
        assertEquals(1, controller.snapshot(d1End + MonotonicTime.msToNanos(299_999L)).activeDegradedStreakCount)
        assertEquals(0, controller.snapshot(d1End + MonotonicTime.msToNanos(300_000L)).activeDegradedStreakCount)

        // 3 eligible DEGRADED windows latch runtimeSticky and switch policy to LITE.
        val sStart = d1End + MonotonicTime.msToNanos(305_000L)
        controller.onWindowSummary(makeSummary(ctx, sStart, classification = RuntimeHealthWindowClass.DEGRADED))
        controller.onWindowSummary(makeSummary(ctx, sStart + MonotonicTime.msToNanos(5_000L), classification = RuntimeHealthWindowClass.DEGRADED))
        assertFalse(controller.currentRuntimeHealth(ctx.packageId, ctx.effectiveTier, sStart + MonotonicTime.msToNanos(10_000L)).runtimeDegradedSticky)

        controller.onWindowSummary(makeSummary(ctx, sStart + MonotonicTime.msToNanos(10_000L), classification = RuntimeHealthWindowClass.DEGRADED))
        val health = controller.currentRuntimeHealth(ctx.packageId, ctx.effectiveTier, sStart + MonotonicTime.msToNanos(15_000L))
        assertTrue(health.runtimeDegradedSticky)
        assertEquals(RuntimeHealthStatus.DEGRADED, health.status)
        val resolved = controller.resolveSelection(schema2Pkg, TierProfile.ULTRA, PathPreference.HIGH, autoBattery = false) as SelectionResult.Resolved
        assertEquals(RenderPathId.LITE, resolved.config.selectedPath)
        assertEquals(SelectionOverrideReason.RUNTIME_HEALTH_ADAPTIVE, resolved.config.overrideReason)

        // Different tier for same package is NOT sticky.
        assertFalse(controller.currentRuntimeHealth(ctx.packageId, TierProfile.BALANCED, sStart + MonotonicTime.msToNanos(15_000L)).runtimeDegradedSticky)
    }

    @Test
    fun degradedWindowsOnLiteOrDefaultPathOrWithAdaptiveOffNeverCreateRuntimeSticky() {
        val clock = FakeMonotonicClock()
        val controller = AdaptiveController(clock)
        controller.setAutoAdaptive(true, clock.nanos)

        val liteCtx = makeContext(path = RenderPathId.LITE)
        controller.setActiveContext(liteCtx, clock.nanos)
        for (i in 0 until 4) {
            val start = clock.nanos + MonotonicTime.msToNanos(5_000L * i)
            assertTrue(controller.onWindowSummary(makeSummary(liteCtx, start, classification = RuntimeHealthWindowClass.DEGRADED)) is SummaryProcessResult.Accepted)
        }
        assertTrue(controller.snapshot().runtimeStickyKeys.isEmpty())

        val defaultCtx = makeContext(path = RenderPathId.DEFAULT)
        controller.setActiveContext(defaultCtx, clock.nanos + MonotonicTime.msToNanos(30_000L))
        for (i in 0 until 4) {
            val start = clock.nanos + MonotonicTime.msToNanos(30_000L + 5_000L * i)
            controller.onWindowSummary(makeSummary(defaultCtx, start, classification = RuntimeHealthWindowClass.DEGRADED))
        }
        assertTrue(controller.snapshot().runtimeStickyKeys.isEmpty())

        val highCtx = makeContext(path = RenderPathId.HIGH)
        controller.setAutoAdaptive(false, clock.nanos + MonotonicTime.msToNanos(60_000L))
        controller.setActiveContext(highCtx, clock.nanos + MonotonicTime.msToNanos(60_000L))
        for (i in 0 until 4) {
            val start = clock.nanos + MonotonicTime.msToNanos(60_000L + 5_000L * i)
            controller.onWindowSummary(makeSummary(highCtx, start, classification = RuntimeHealthWindowClass.DEGRADED))
        }
        assertTrue(controller.snapshot().runtimeStickyKeys.isEmpty())
    }

    @Test
    fun autoAdaptiveOffClearsAllAdaptiveStateButPreservesSafetyAndSevereThermal() {
        val clock = FakeMonotonicClock()
        val ctx = makeContext()
        val controller = AdaptiveController(clock)
        controller.setAutoAdaptive(true, clock.nanos)
        controller.setActiveContext(ctx, clock.nanos)

        val t0 = clock.nanos
        repeat(3) { i ->
            controller.onWindowSummary(makeSummary(ctx, t0 + MonotonicTime.msToNanos(5_000L * i), classification = RuntimeHealthWindowClass.DEGRADED))
        }
        controller.updateSystemSignals(
            thermalLevel = ThermalLevel.MODERATE,
            batteryConstrained = true,
            technicalSafetyActive = true,
            nowNanos = t0 + MonotonicTime.msToNanos(15_000L),
        )
        controller.onThermalLevelChanged(ThermalLevel.LIGHT, nowNanos = t0 + MonotonicTime.msToNanos(20_000L))

        val beforeOff = controller.snapshot(t0 + MonotonicTime.msToNanos(20_000L))
        assertTrue(beforeOff.runtimeStickyKeys.isNotEmpty())
        assertEquals(ThermalAdaptiveState.THERMAL_COOLDOWN, beforeOff.thermalAdaptiveState)
        assertNotNull(beforeOff.cooldownEndNanos)

        controller.setAutoAdaptive(false, t0 + MonotonicTime.msToNanos(21_000L))
        val afterOff = controller.snapshot(t0 + MonotonicTime.msToNanos(21_000L))
        assertFalse(afterOff.autoAdaptive)
        assertTrue(afterOff.runtimeStickyKeys.isEmpty())
        assertEquals(0, afterOff.activeDegradedStreakCount)
        assertEquals(ThermalAdaptiveState.INACTIVE, afterOff.thermalAdaptiveState)
        assertNull(afterOff.cooldownEndNanos)
        assertEquals(0, afterOff.thermalVerifyHealthyCount)
        assertTrue(afterOff.technicalSafetyActive)
        assertTrue(afterOff.batteryConstrained)
        assertEquals(ThermalLevel.LIGHT, afterOff.thermalLevel)
    }

    @Test
    fun thermalCooldownVerificationRequiresThreeEligibleHealthyWindowsAndHandlesNeutralAndDegraded() {
        val clock = FakeMonotonicClock()
        val ctx = makeContext()
        val controller = AdaptiveController(clock)
        controller.setAutoAdaptive(true, clock.nanos)
        controller.setActiveContext(ctx, clock.nanos)

        val t0 = clock.nanos
        controller.onThermalLevelChanged(ThermalLevel.MODERATE, t0)
        assertEquals(ThermalAdaptiveState.THERMAL_MODERATE_ACTIVE, controller.snapshot(t0).thermalAdaptiveState)

        // Drop to LIGHT starts 60,000 ms cooldown.
        val cooldownStart = t0 + MonotonicTime.msToNanos(1_000L)
        val cooldownEnd = cooldownStart + MonotonicTime.msToNanos(60_000L)
        controller.onThermalLevelChanged(ThermalLevel.LIGHT, cooldownStart)
        assertEquals(ThermalAdaptiveState.THERMAL_COOLDOWN, controller.snapshot(cooldownStart).thermalAdaptiveState)
        assertEquals(cooldownEnd, controller.snapshot(cooldownStart).cooldownEndNanos)

        // Healthy window spanning across cooldownEndNanos MUST NOT count.
        controller.onWindowSummary(
            makeSummary(
                ctx,
                startNanos = cooldownEnd - MonotonicTime.msToNanos(1_000L),
                durationMs = 5_000L,
                classification = RuntimeHealthWindowClass.HEALTHY,
            ),
        )
        assertEquals(ThermalAdaptiveState.THERMAL_VERIFYING, controller.snapshot(cooldownEnd + MonotonicTime.msToNanos(4_000L)).thermalAdaptiveState)
        assertEquals(0, controller.snapshot(cooldownEnd + MonotonicTime.msToNanos(4_000L)).thermalVerifyHealthyCount)

        // 2 eligible HEALTHY windows starting at or after cooldownEndNanos.
        controller.onWindowSummary(makeSummary(ctx, cooldownEnd, classification = RuntimeHealthWindowClass.HEALTHY))
        assertEquals(1, controller.snapshot(cooldownEnd + MonotonicTime.msToNanos(5_000L)).thermalVerifyHealthyCount)
        controller.onWindowSummary(makeSummary(ctx, cooldownEnd + MonotonicTime.msToNanos(5_000L), classification = RuntimeHealthWindowClass.HEALTHY))
        assertEquals(2, controller.snapshot(cooldownEnd + MonotonicTime.msToNanos(10_000L)).thermalVerifyHealthyCount)

        // NEUTRAL during THERMAL_VERIFYING resets healthyCount = 0 WITHOUT restarting cooldown.
        controller.onWindowSummary(makeSummary(ctx, cooldownEnd + MonotonicTime.msToNanos(10_000L), classification = RuntimeHealthWindowClass.NEUTRAL))
        val afterNeutral = controller.snapshot(cooldownEnd + MonotonicTime.msToNanos(15_000L))
        assertEquals(ThermalAdaptiveState.THERMAL_VERIFYING, afterNeutral.thermalAdaptiveState)
        assertEquals(0, afterNeutral.thermalVerifyHealthyCount)
        assertEquals(cooldownEnd, afterNeutral.cooldownEndNanos)

        // DEGRADED during THERMAL_VERIFYING restarts cooldown to windowEnd + 60,000 ms.
        val degStart = cooldownEnd + MonotonicTime.msToNanos(15_000L)
        val degEnd = degStart + MonotonicTime.msToNanos(5_000L)
        controller.onWindowSummary(makeSummary(ctx, degStart, classification = RuntimeHealthWindowClass.DEGRADED))
        val afterDeg = controller.snapshot(degEnd)
        assertEquals(ThermalAdaptiveState.THERMAL_COOLDOWN, afterDeg.thermalAdaptiveState)
        assertEquals(degEnd + MonotonicTime.msToNanos(60_000L), afterDeg.cooldownEndNanos)
        assertEquals(0, afterDeg.thermalVerifyHealthyCount)

        // Complete new cooldown + 3 consecutive eligible HEALTHY windows -> INACTIVE.
        val newCooldownEnd = degEnd + MonotonicTime.msToNanos(60_000L)
        repeat(3) { i ->
            controller.onWindowSummary(
                makeSummary(ctx, newCooldownEnd + MonotonicTime.msToNanos(5_000L * i), classification = RuntimeHealthWindowClass.HEALTHY),
            )
        }
        val recovered = controller.snapshot(newCooldownEnd + MonotonicTime.msToNanos(15_000L))
        assertEquals(ThermalAdaptiveState.INACTIVE, recovered.thermalAdaptiveState)
        assertNull(recovered.cooldownEndNanos)
        assertEquals(0, recovered.thermalVerifyHealthyCount)
    }

    @Test
    fun thermalRecoveryDoesNotClearRuntimeStickyDegradation() {
        val clock = FakeMonotonicClock()
        val ctx = makeContext()
        val controller = AdaptiveController(clock)
        controller.setAutoAdaptive(true, clock.nanos)
        controller.setActiveContext(ctx, clock.nanos)

        val t0 = clock.nanos
        repeat(3) { i ->
            controller.onWindowSummary(makeSummary(ctx, t0 + MonotonicTime.msToNanos(5_000L * i), classification = RuntimeHealthWindowClass.DEGRADED))
        }
        controller.onThermalLevelChanged(ThermalLevel.MODERATE, t0 + MonotonicTime.msToNanos(15_000L))
        controller.onThermalLevelChanged(ThermalLevel.NONE, t0 + MonotonicTime.msToNanos(16_000L))

        val cooldownEnd = t0 + MonotonicTime.msToNanos(76_000L)
        repeat(3) { i ->
            controller.onWindowSummary(makeSummary(ctx, cooldownEnd + MonotonicTime.msToNanos(5_000L * i), classification = RuntimeHealthWindowClass.HEALTHY))
        }

        val state = controller.snapshot(cooldownEnd + MonotonicTime.msToNanos(15_000L))
        assertEquals(ThermalAdaptiveState.INACTIVE, state.thermalAdaptiveState)
        assertTrue(RuntimeStickyKey(ctx.packageId, ctx.effectiveTier) in state.runtimeStickyKeys)

        val resolved = controller.resolveSelection(schema2Pkg, TierProfile.ULTRA, PathPreference.HIGH, autoBattery = false, nowNanos = cooldownEnd + MonotonicTime.msToNanos(15_000L)) as SelectionResult.Resolved
        assertEquals(RenderPathId.LITE, resolved.config.selectedPath)
        assertEquals(SelectionOverrideReason.RUNTIME_HEALTH_ADAPTIVE, resolved.config.overrideReason)
    }

    @Test
    fun rejectsEveryInvalidOrMismatchedSummaryWithoutMutatingState() {
        val clock = FakeMonotonicClock()
        val controller = AdaptiveController(clock)
        controller.setAutoAdaptive(true, clock.nanos)
        val ctx = makeContext()

        // No active context yet.
        assertEquals(
            SummaryProcessResult.Rejected(SummaryRejectionReason.NO_ACTIVE_CONTEXT),
            controller.onWindowSummary(makeSummary(ctx, clock.nanos, classification = RuntimeHealthWindowClass.DEGRADED)),
        )

        val invalidationTs = clock.nanos + MonotonicTime.msToNanos(10_000L)
        controller.setActiveContext(ctx, invalidationTs)
        controller.onThermalLevelChanged(ThermalLevel.MODERATE, invalidationTs)
        controller.onThermalLevelChanged(ThermalLevel.NONE, invalidationTs + MonotonicTime.msToNanos(1_000L))
        val baseline = controller.snapshot(invalidationTs + MonotonicTime.msToNanos(1_000L))

        val badCases = listOf(
            SummaryRejectionReason.NON_LIVE_ENGINE to makeSummary(ctx, invalidationTs, classification = RuntimeHealthWindowClass.DEGRADED, engineRole = EngineRole.PREVIEW),
            SummaryRejectionReason.PARTIAL_OR_INVALID_WINDOW to makeSummary(ctx, invalidationTs, classification = RuntimeHealthWindowClass.DEGRADED, isPartial = true),
            SummaryRejectionReason.PARTIAL_OR_INVALID_WINDOW to makeSummary(ctx, invalidationTs, classification = RuntimeHealthWindowClass.DEGRADED, isValid = false),
            SummaryRejectionReason.PACKAGE_ID_MISMATCH to makeSummary(ctx, invalidationTs, classification = RuntimeHealthWindowClass.DEGRADED, packageId = null),
            SummaryRejectionReason.PACKAGE_ID_MISMATCH to makeSummary(ctx, invalidationTs, classification = RuntimeHealthWindowClass.DEGRADED, packageId = "other-pkg"),
            SummaryRejectionReason.PACKAGE_CONTENT_HASH_MISMATCH to makeSummary(ctx, invalidationTs, classification = RuntimeHealthWindowClass.DEGRADED, hash = null),
            SummaryRejectionReason.PACKAGE_CONTENT_HASH_MISMATCH to makeSummary(ctx, invalidationTs, classification = RuntimeHealthWindowClass.DEGRADED, hash = "b".repeat(64)),
            SummaryRejectionReason.ACTIVE_PATH_MISMATCH to makeSummary(ctx, invalidationTs, classification = RuntimeHealthWindowClass.DEGRADED, activePath = null),
            SummaryRejectionReason.ACTIVE_PATH_MISMATCH to makeSummary(ctx, invalidationTs, classification = RuntimeHealthWindowClass.DEGRADED, activePath = RenderPathId.LITE),
            SummaryRejectionReason.EFFECTIVE_TIER_MISMATCH to makeSummary(ctx, invalidationTs, classification = RuntimeHealthWindowClass.DEGRADED, effectiveTier = null),
            SummaryRejectionReason.EFFECTIVE_TIER_MISMATCH to makeSummary(ctx, invalidationTs, classification = RuntimeHealthWindowClass.DEGRADED, effectiveTier = TierProfile.BALANCED),
            SummaryRejectionReason.CONTEXT_KEY_MISMATCH to makeSummary(ctx, invalidationTs, classification = RuntimeHealthWindowClass.DEGRADED, contextKey = null),
            SummaryRejectionReason.CONTEXT_KEY_MISMATCH to makeSummary(ctx, invalidationTs, classification = RuntimeHealthWindowClass.DEGRADED, contextKey = makeContext(width = 720, height = 1600).contextKey),
            SummaryRejectionReason.NON_POSITIVE_WINDOW_DURATION to makeSummary(ctx, invalidationTs, durationMs = 0L, classification = RuntimeHealthWindowClass.DEGRADED),
            SummaryRejectionReason.NON_POSITIVE_WINDOW_DURATION to makeSummary(ctx, invalidationTs, durationMs = -100L, classification = RuntimeHealthWindowClass.DEGRADED),
            SummaryRejectionReason.BEFORE_CONTEXT_INVALIDATION to makeSummary(ctx, invalidationTs - 1L, classification = RuntimeHealthWindowClass.DEGRADED),
        )

        for ((expectedReason, summary) in badCases) {
            assertEquals(
                SummaryProcessResult.Rejected(expectedReason),
                controller.onWindowSummary(summary),
            )
            assertEquals(baseline, controller.snapshot(invalidationTs + MonotonicTime.msToNanos(1_000L)))
        }
    }

    @Test
    fun contentHashChangeInvalidatesStickyAndRefreshTransitionIsNoOp() {
        val clock = FakeMonotonicClock()
        val ctxV1 = makeContext(hash = "1".repeat(64))
        val controller = AdaptiveController(clock)
        controller.setAutoAdaptive(true, clock.nanos)
        controller.setActiveContext(ctxV1, clock.nanos)

        val t0 = clock.nanos
        repeat(3) { i ->
            controller.onWindowSummary(makeSummary(ctxV1, t0 + MonotonicTime.msToNanos(5_000L * i), classification = RuntimeHealthWindowClass.DEGRADED))
        }
        assertTrue(RuntimeStickyKey(ctxV1.packageId, ctxV1.effectiveTier) in controller.snapshot(t0 + MonotonicTime.msToNanos(15_000L)).runtimeStickyKeys)

        controller.onDisplayRefreshTransition()
        assertEquals(ctxV1, controller.snapshot(t0 + MonotonicTime.msToNanos(15_000L)).activeContext)
        assertTrue(RuntimeStickyKey(ctxV1.packageId, ctxV1.effectiveTier) in controller.snapshot(t0 + MonotonicTime.msToNanos(15_000L)).runtimeStickyKeys)

        val ctxV2 = makeContext(hash = "2".repeat(64))
        controller.setActiveContext(ctxV2, t0 + MonotonicTime.msToNanos(20_000L))
        assertTrue(controller.snapshot(t0 + MonotonicTime.msToNanos(20_000L)).runtimeStickyKeys.isEmpty())
    }

    @Test
    fun runtimeStickyAndDegradedQueuesInvalidateAcrossAllEnvironmentAndIndirectHashChanges() {
        val scenarios = listOf(
            "shortEdgePx" to makeContext(width = 720, height = 2400),
            "longEdgePx" to makeContext(width = 1080, height = 1600),
            "glVendor" to makeContext(glVendor = "ARM"),
            "glRenderer" to makeContext(glRenderer = "Mali-G720"),
            "glVersion" to makeContext(glVersion = "OpenGL ES 3.1"),
            "effectiveTierFpsCap" to makeContext(fpsCap = 30),
        )

        for ((label, changedCtx) in scenarios) {
            // Test latched runtimeSticky invalidation.
            val stickyClock = FakeMonotonicClock()
            val stickyController = AdaptiveController(stickyClock)
            val baseCtx = makeContext()
            stickyController.setAutoAdaptive(true, stickyClock.nanos)
            stickyController.setActiveContext(baseCtx, stickyClock.nanos)

            val t0 = stickyClock.nanos
            repeat(3) { i ->
                stickyController.onWindowSummary(
                    makeSummary(baseCtx, t0 + MonotonicTime.msToNanos(5_000L * i), classification = RuntimeHealthWindowClass.DEGRADED),
                )
            }
            assertTrue("Expected sticky before $label change", RuntimeStickyKey(baseCtx.packageId, baseCtx.effectiveTier) in stickyController.snapshot(t0 + MonotonicTime.msToNanos(15_000L)).runtimeStickyKeys)

            val changeTs = t0 + MonotonicTime.msToNanos(20_000L)
            stickyController.setActiveContext(changedCtx, changeTs)
            val afterSticky = stickyController.snapshot(changeTs)
            assertTrue("Sticky must clear on $label change", afterSticky.runtimeStickyKeys.isEmpty())
            assertEquals("Streak must clear on $label change", 0, afterSticky.activeDegradedStreakCount)
            assertFalse("Health must not report sticky after $label change", stickyController.currentRuntimeHealth(changedCtx.packageId, changedCtx.effectiveTier, changeTs).runtimeDegradedSticky)
            val resolved = stickyController.resolveSelection(schema2Pkg, TierProfile.ULTRA, PathPreference.HIGH, autoBattery = false, nowNanos = changeTs) as SelectionResult.Resolved
            assertEquals("Path must return to HIGH after $label change", RenderPathId.HIGH, resolved.config.selectedPath)

            // Test partial degradedQueue (2 windows) invalidation.
            val streakClock = FakeMonotonicClock()
            val streakController = AdaptiveController(streakClock)
            streakController.setAutoAdaptive(true, streakClock.nanos)
            streakController.setActiveContext(baseCtx, streakClock.nanos)

            val s0 = streakClock.nanos
            repeat(2) { i ->
                streakController.onWindowSummary(
                    makeSummary(baseCtx, s0 + MonotonicTime.msToNanos(5_000L * i), classification = RuntimeHealthWindowClass.DEGRADED),
                )
            }
            assertEquals("Expected partial streak=2 before $label change", 2, streakController.snapshot(s0 + MonotonicTime.msToNanos(10_000L)).activeDegradedStreakCount)

            val sChangeTs = s0 + MonotonicTime.msToNanos(15_000L)
            streakController.setActiveContext(changedCtx, sChangeTs)
            assertEquals("Partial streak must clear on $label change", 0, streakController.snapshot(sChangeTs).activeDegradedStreakCount)
            // One more degraded window in new context must start at streak=1, not latch sticky.
            streakController.onWindowSummary(makeSummary(changedCtx, sChangeTs, classification = RuntimeHealthWindowClass.DEGRADED))
            val afterOneNew = streakController.snapshot(sChangeTs + MonotonicTime.msToNanos(5_000L))
            assertEquals("New context streak must be 1 after $label change", 1, afterOneNew.activeDegradedStreakCount)
            assertTrue("New context must not latch sticky from old streak on $label change", afterOneNew.runtimeStickyKeys.isEmpty())
        }

        // Indirect packageContentHash changes: pkgA(H1) -> pkgB -> pkgA(H2) and pkgA(H1) -> null -> pkgA(H2).
        val intermediates: List<Pair<String, ActiveAdaptiveContext?>> = listOf(
            "via pkgB" to makeContext(packageId = "pkg-beta", hash = "b".repeat(64)),
            "via null" to null,
        )
        for ((label, intermediate) in intermediates) {
            val clock = FakeMonotonicClock()
            val controller = AdaptiveController(clock)
            val ctxA1 = makeContext(packageId = "pkg-alpha", hash = "1".repeat(64))
            val ctxA2 = makeContext(packageId = "pkg-alpha", hash = "2".repeat(64))
            controller.setAutoAdaptive(true, clock.nanos)
            controller.setActiveContext(ctxA1, clock.nanos)

            val t0 = clock.nanos
            repeat(3) { i ->
                controller.onWindowSummary(
                    makeSummary(ctxA1, t0 + MonotonicTime.msToNanos(5_000L * i), classification = RuntimeHealthWindowClass.DEGRADED),
                )
            }
            assertTrue(RuntimeStickyKey("pkg-alpha", TierProfile.ULTRA) in controller.snapshot(t0 + MonotonicTime.msToNanos(15_000L)).runtimeStickyKeys)

            controller.setActiveContext(intermediate, t0 + MonotonicTime.msToNanos(20_000L))
            controller.setActiveContext(ctxA2, t0 + MonotonicTime.msToNanos(25_000L))
            val afterH2 = controller.snapshot(t0 + MonotonicTime.msToNanos(25_000L))
            assertTrue("Indirect hash change ($label) must clear sticky", afterH2.runtimeStickyKeys.isEmpty())
            assertEquals("Indirect hash change ($label) must clear streak", 0, afterH2.activeDegradedStreakCount)
            assertFalse(controller.currentRuntimeHealth("pkg-alpha", TierProfile.ULTRA, t0 + MonotonicTime.msToNanos(25_000L)).runtimeDegradedSticky)
            val resolved = controller.resolveSelection(schema2Pkg, TierProfile.ULTRA, PathPreference.HIGH, autoBattery = false, nowNanos = t0 + MonotonicTime.msToNanos(25_000L)) as SelectionResult.Resolved
            assertEquals(RenderPathId.HIGH, resolved.config.selectedPath)

            // Also verify partial streak (2 windows) cannot survive indirect hash change.
            val pClock = FakeMonotonicClock()
            val pController = AdaptiveController(pClock)
            pController.setAutoAdaptive(true, pClock.nanos)
            pController.setActiveContext(ctxA1, pClock.nanos)
            val p0 = pClock.nanos
            repeat(2) { i ->
                pController.onWindowSummary(
                    makeSummary(ctxA1, p0 + MonotonicTime.msToNanos(5_000L * i), classification = RuntimeHealthWindowClass.DEGRADED),
                )
            }
            pController.setActiveContext(intermediate, p0 + MonotonicTime.msToNanos(15_000L))
            pController.setActiveContext(ctxA2, p0 + MonotonicTime.msToNanos(20_000L))
            assertEquals(0, pController.snapshot(p0 + MonotonicTime.msToNanos(20_000L)).activeDegradedStreakCount)
            pController.onWindowSummary(makeSummary(ctxA2, p0 + MonotonicTime.msToNanos(20_000L), classification = RuntimeHealthWindowClass.DEGRADED))
            assertEquals(1, pController.snapshot(p0 + MonotonicTime.msToNanos(25_000L)).activeDegradedStreakCount)
            assertTrue(pController.snapshot(p0 + MonotonicTime.msToNanos(25_000L)).runtimeStickyKeys.isEmpty())
        }
    }

    @Test
    fun runtimeStickyAndStreakSurviveTierRoundTripOrientationSwapAndRefreshTransition() {
        val clock = FakeMonotonicClock()
        val controller = AdaptiveController(clock)
        val ultraCtx = makeContext(tier = TierProfile.ULTRA, width = 1080, height = 2400)
        val balancedCtx = makeContext(tier = TierProfile.BALANCED, width = 1080, height = 2400)
        val rotatedUltraCtx = makeContext(tier = TierProfile.ULTRA, width = 2400, height = 1080)
        controller.setAutoAdaptive(true, clock.nanos)
        controller.setActiveContext(ultraCtx, clock.nanos)

        val t0 = clock.nanos
        repeat(3) { i ->
            controller.onWindowSummary(
                makeSummary(ultraCtx, t0 + MonotonicTime.msToNanos(5_000L * i), classification = RuntimeHealthWindowClass.DEGRADED),
            )
        }
        val key = RuntimeStickyKey(ultraCtx.packageId, TierProfile.ULTRA)
        assertTrue(key in controller.snapshot(t0 + MonotonicTime.msToNanos(15_000L)).runtimeStickyKeys)
        assertEquals(3, controller.snapshot(t0 + MonotonicTime.msToNanos(15_000L)).activeDegradedStreakCount)

        // ULTRA -> BALANCED -> ULTRA in identical environment preserves ("pkg-alpha", ULTRA) sticky & streak.
        controller.setActiveContext(balancedCtx, t0 + MonotonicTime.msToNanos(20_000L))
        assertTrue(key in controller.snapshot(t0 + MonotonicTime.msToNanos(20_000L)).runtimeStickyKeys)
        assertFalse(controller.currentRuntimeHealth(ultraCtx.packageId, TierProfile.BALANCED, t0 + MonotonicTime.msToNanos(20_000L)).runtimeDegradedSticky)
        controller.setActiveContext(ultraCtx, t0 + MonotonicTime.msToNanos(25_000L))
        assertTrue(key in controller.snapshot(t0 + MonotonicTime.msToNanos(25_000L)).runtimeStickyKeys)
        assertEquals(3, controller.snapshot(t0 + MonotonicTime.msToNanos(25_000L)).activeDegradedStreakCount)
        assertTrue(controller.currentRuntimeHealth(ultraCtx.packageId, TierProfile.ULTRA, t0 + MonotonicTime.msToNanos(25_000L)).runtimeDegradedSticky)

        // Orientation swap 1080x2400 <-> 2400x1080 keeps normalized key, sticky, and streak intact.
        assertEquals(ultraCtx.contextKey, rotatedUltraCtx.contextKey)
        controller.setActiveContext(rotatedUltraCtx, t0 + MonotonicTime.msToNanos(30_000L))
        assertTrue(key in controller.snapshot(t0 + MonotonicTime.msToNanos(30_000L)).runtimeStickyKeys)
        assertEquals(3, controller.snapshot(t0 + MonotonicTime.msToNanos(30_000L)).activeDegradedStreakCount)

        // Display refresh transition preserves sticky and streak intact.
        controller.onDisplayRefreshTransition()
        assertTrue(key in controller.snapshot(t0 + MonotonicTime.msToNanos(30_000L)).runtimeStickyKeys)
        assertEquals(3, controller.snapshot(t0 + MonotonicTime.msToNanos(30_000L)).activeDegradedStreakCount)
    }

    @Test
    fun thermalAndTierStayConsistentWithPowerGovernorAcrossModerateCooldownVerifyingAndMixedStates() {
        val clock = FakeMonotonicClock()
        val governor = PowerGovernor()
        val controller = AdaptiveController(clock)
        val highCtx = makeContext(path = RenderPathId.HIGH, tier = TierProfile.ULTRA)
        val liteBalancedCtx = makeContext(path = RenderPathId.LITE, tier = TierProfile.BALANCED)
        val liteUltraCtx = makeContext(path = RenderPathId.LITE, tier = TierProfile.ULTRA)

        val t0 = clock.nanos
        controller.setAutoAdaptive(true, t0)
        controller.setActiveContext(highCtx, t0)

        // 1. THERMAL_MODERATE_ACTIVE: both PowerGovernor and AdaptiveController resolve BALANCED; Path is LITE.
        controller.onThermalLevelChanged(ThermalLevel.MODERATE, t0)
        val govModerate = governor.evaluate(TierProfile.ULTRA, autoBattery = false, PowerSnapshot(thermalLevel = ThermalLevel.MODERATE), autoAdaptive = true)
        val resModerate = controller.resolveSelection(schema2Pkg, TierProfile.ULTRA, PathPreference.HIGH, autoBattery = false, nowNanos = t0) as SelectionResult.Resolved
        assertEquals(ThermalAdaptiveState.THERMAL_MODERATE_ACTIVE, controller.snapshot(t0).thermalAdaptiveState)
        assertEquals(TierProfile.BALANCED, govModerate.effectiveTier)
        assertEquals(govModerate.effectiveTier, resModerate.config.effectiveTier)
        assertEquals(RenderPathId.LITE, resModerate.config.selectedPath)
        assertEquals(SelectionOverrideReason.THERMAL_MODERATE_ADAPTIVE, resModerate.config.overrideReason)

        // 2. THERMAL_COOLDOWN (MODERATE -> LIGHT): Tier immediately restores to ULTRA; Path stays LITE.
        controller.setActiveContext(liteBalancedCtx, t0)
        val cooldownStart = t0 + MonotonicTime.msToNanos(1_000L)
        controller.onThermalLevelChanged(ThermalLevel.LIGHT, cooldownStart)
        val govLight = governor.evaluate(TierProfile.ULTRA, autoBattery = false, PowerSnapshot(thermalLevel = ThermalLevel.LIGHT), autoAdaptive = true)
        val resCooldown = controller.resolveSelection(schema2Pkg, TierProfile.ULTRA, PathPreference.HIGH, autoBattery = false, nowNanos = cooldownStart) as SelectionResult.Resolved
        assertEquals(ThermalAdaptiveState.THERMAL_COOLDOWN, controller.snapshot(cooldownStart).thermalAdaptiveState)
        assertEquals(TierProfile.ULTRA, govLight.effectiveTier)
        assertEquals(govLight.effectiveTier, resCooldown.config.effectiveTier)
        assertEquals(RenderPathId.LITE, resCooldown.config.selectedPath)
        assertEquals(SelectionOverrideReason.THERMAL_MODERATE_ADAPTIVE, resCooldown.config.overrideReason)

        // DEGRADED arriving DURING THERMAL_COOLDOWN (on LITE path) restarts cooldown and never latches runtimeSticky.
        controller.setActiveContext(liteUltraCtx, cooldownStart)
        val degStart = cooldownStart + MonotonicTime.msToNanos(10_000L)
        val degEnd = degStart + MonotonicTime.msToNanos(5_000L)
        val restartedCooldownEnd = degEnd + MonotonicTime.msToNanos(60_000L)
        controller.onWindowSummary(makeSummary(liteUltraCtx, degStart, classification = RuntimeHealthWindowClass.DEGRADED))
        val afterMidCooldownDeg = controller.snapshot(degEnd)
        assertEquals(ThermalAdaptiveState.THERMAL_COOLDOWN, afterMidCooldownDeg.thermalAdaptiveState)
        assertEquals(restartedCooldownEnd, afterMidCooldownDeg.cooldownEndNanos)
        assertTrue(afterMidCooldownDeg.runtimeStickyKeys.isEmpty())
        val resAfterRestart = controller.resolveSelection(schema2Pkg, TierProfile.ULTRA, PathPreference.HIGH, autoBattery = false, nowNanos = degEnd) as SelectionResult.Resolved
        assertEquals(govLight.effectiveTier, resAfterRestart.config.effectiveTier)
        assertEquals(RenderPathId.LITE, resAfterRestart.config.selectedPath)
        assertEquals(SelectionOverrideReason.THERMAL_MODERATE_ADAPTIVE, resAfterRestart.config.overrideReason)

        // 3. THERMAL_VERIFYING (cooldown expired, < 3 healthy windows): Tier stays ULTRA; Path stays LITE until 3 healthy windows.
        val snapVerifying = controller.snapshot(restartedCooldownEnd)
        assertEquals(ThermalAdaptiveState.THERMAL_VERIFYING, snapVerifying.thermalAdaptiveState)
        val resVerifying = controller.resolveSelection(schema2Pkg, TierProfile.ULTRA, PathPreference.HIGH, autoBattery = false, nowNanos = restartedCooldownEnd) as SelectionResult.Resolved
        assertEquals(govLight.effectiveTier, resVerifying.config.effectiveTier)
        assertEquals(RenderPathId.LITE, resVerifying.config.selectedPath)
        assertEquals(SelectionOverrideReason.THERMAL_MODERATE_ADAPTIVE, resVerifying.config.overrideReason)

        repeat(3) { i ->
            controller.onWindowSummary(
                makeSummary(liteUltraCtx, restartedCooldownEnd + MonotonicTime.msToNanos(5_000L * i), classification = RuntimeHealthWindowClass.HEALTHY),
            )
        }
        val afterVerifyTime = restartedCooldownEnd + MonotonicTime.msToNanos(15_000L)
        val resRecovered = controller.resolveSelection(schema2Pkg, TierProfile.ULTRA, PathPreference.HIGH, autoBattery = false, nowNanos = afterVerifyTime) as SelectionResult.Resolved
        assertEquals(ThermalAdaptiveState.INACTIVE, controller.snapshot(afterVerifyTime).thermalAdaptiveState)
        assertEquals(TierProfile.ULTRA, resRecovered.config.effectiveTier)
        assertEquals(RenderPathId.HIGH, resRecovered.config.selectedPath)
        assertNull(resRecovered.config.overrideReason)

        // 4. Mixed runtime sticky + thermal cooldown: Tier follows PowerGovernor (ULTRA on NONE), Path stays LITE (RUNTIME_HEALTH_ADAPTIVE).
        controller.setActiveContext(highCtx, afterVerifyTime)
        repeat(3) { i ->
            controller.onWindowSummary(
                makeSummary(highCtx, afterVerifyTime + MonotonicTime.msToNanos(5_000L * i), classification = RuntimeHealthWindowClass.DEGRADED),
            )
        }
        val mixedModTs = afterVerifyTime + MonotonicTime.msToNanos(15_000L)
        controller.onThermalLevelChanged(ThermalLevel.MODERATE, mixedModTs)
        val govMixedMod = governor.evaluate(TierProfile.ULTRA, autoBattery = false, PowerSnapshot(thermalLevel = ThermalLevel.MODERATE), autoAdaptive = true)
        val resMixedMod = controller.resolveSelection(schema2Pkg, TierProfile.ULTRA, PathPreference.HIGH, autoBattery = false, nowNanos = mixedModTs) as SelectionResult.Resolved
        assertEquals(govMixedMod.effectiveTier, resMixedMod.config.effectiveTier)
        assertEquals(TierProfile.BALANCED, resMixedMod.config.effectiveTier)
        assertEquals(RenderPathId.LITE, resMixedMod.config.selectedPath)

        val mixedCoolTs = mixedModTs + MonotonicTime.msToNanos(1_000L)
        controller.onThermalLevelChanged(ThermalLevel.NONE, mixedCoolTs)
        val govMixedNone = governor.evaluate(TierProfile.ULTRA, autoBattery = false, PowerSnapshot(thermalLevel = ThermalLevel.NONE), autoAdaptive = true)
        val resMixedCooldown = controller.resolveSelection(schema2Pkg, TierProfile.ULTRA, PathPreference.HIGH, autoBattery = false, nowNanos = mixedCoolTs) as SelectionResult.Resolved
        assertEquals(ThermalAdaptiveState.THERMAL_COOLDOWN, controller.snapshot(mixedCoolTs).thermalAdaptiveState)
        assertEquals(govMixedNone.effectiveTier, resMixedCooldown.config.effectiveTier)
        assertEquals(TierProfile.ULTRA, resMixedCooldown.config.effectiveTier)
        assertEquals(RenderPathId.LITE, resMixedCooldown.config.selectedPath)
        assertEquals(SelectionOverrideReason.RUNTIME_HEALTH_ADAPTIVE, resMixedCooldown.config.overrideReason)

        // 5. Auto Adaptive OFF: MODERATE -> NONE keeps both PowerGovernor and SelectionPolicy at ULTRA / HIGH.
        controller.setAutoAdaptive(false, mixedCoolTs + MonotonicTime.msToNanos(1_000L))
        controller.onThermalLevelChanged(ThermalLevel.MODERATE, mixedCoolTs + MonotonicTime.msToNanos(2_000L))
        val govOffMod = governor.evaluate(TierProfile.ULTRA, autoBattery = false, PowerSnapshot(thermalLevel = ThermalLevel.MODERATE), autoAdaptive = false)
        val resOffMod = controller.resolveSelection(schema2Pkg, TierProfile.ULTRA, PathPreference.HIGH, autoBattery = false, nowNanos = mixedCoolTs + MonotonicTime.msToNanos(2_000L)) as SelectionResult.Resolved
        assertEquals(ThermalAdaptiveState.INACTIVE, controller.snapshot(mixedCoolTs + MonotonicTime.msToNanos(2_000L)).thermalAdaptiveState)
        assertEquals(TierProfile.ULTRA, govOffMod.effectiveTier)
        assertEquals(govOffMod.effectiveTier, resOffMod.config.effectiveTier)
        assertEquals(RenderPathId.HIGH, resOffMod.config.selectedPath)
        assertNull(resOffMod.config.overrideReason)
    }
}
