package com.izakfoster.vitro.gl

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GpuPassTimerTest {

    private class FakeGpuTimerBackend : GpuTimerBackend {
        var nextId: Int = 100
        val generatedIds = mutableListOf<Int>()
        val deletedIds = mutableListOf<Int>()
        val begunIds = mutableListOf<Int>()
        var endCalls: Int = 0

        val availabilityById = mutableMapOf<Int, Boolean>()
        val durationNanosById = mutableMapOf<Int, Long>()
        val saturatedById = mutableMapOf<Int, Boolean>()
        val resultReads = mutableListOf<Int>()

        var disjointQueue = ArrayDeque<Boolean>()
        var disjointChecks: Int = 0
        var beginError: Int = 0
        var endError: Int = 0
        var availError: Int = 0
        var resultError: Int = 0
        var disjointError: Int = 0
        var failGenQueries: Boolean = false

        override fun genQueries(count: Int): IntArray {
            if (failGenQueries) return IntArray(0)
            val ids = IntArray(count) { nextId++ }
            generatedIds.addAll(ids.toList())
            return ids
        }

        override fun deleteQueries(ids: IntArray) {
            deletedIds.addAll(ids.toList())
        }

        override fun beginTimeElapsedQuery(queryId: Int): Int {
            begunIds.add(queryId)
            return beginError
        }

        override fun endTimeElapsedQuery(): Int {
            endCalls++
            return endError
        }

        override fun isQueryResultAvailable(queryId: Int): QueryAvailableResult {
            if (availError != 0) return QueryAvailableResult.GlError(availError)
            return QueryAvailableResult.Ok(availabilityById[queryId] == true)
        }

        override fun getQueryResultNanos(queryId: Int): QueryDurationResult {
            resultReads.add(queryId)
            if (resultError != 0) return QueryDurationResult.GlError(resultError)
            return QueryDurationResult.Ok(
                durationNanos = durationNanosById[queryId] ?: 0L,
                saturated = saturatedById[queryId] == true,
            )
        }

        override fun checkAndClearDisjoint(): DisjointResult {
            disjointChecks++
            if (disjointError != 0) return DisjointResult.GlError(disjointError)
            val value = if (disjointQueue.isNotEmpty()) disjointQueue.removeFirst() else false
            return DisjointResult.Ok(value)
        }
    }

    private fun supportedCaps(bits: Int = 64) = GpuTimerQuerySupport(
        extensionAdvertised = true,
        supported = true,
        counterBits = bits,
        unavailableReason = null,
    )

    private fun completePassSample(
        timer: GpuPassTimer,
        backend: FakeGpuTimerBackend,
        pass: GpuPass,
        durationNanos: Long,
        recordInStats: Boolean = true,
        isSustainedPhase: Boolean = recordInStats,
    ) {
        assertTrue(timer.beginPass(pass, recordInStats = recordInStats))
        timer.endPass(pass)
        val id = backend.begunIds.last()
        backend.availabilityById[id] = true
        backend.durationNanosById[id] = durationNanos
        timer.pollCompletedQueries(isSustainedPhase = isSustainedPhase)
    }

    @Test
    fun allocatesFourSlotsPerPassAndProtectsInFlightSlotsWhenRingIsFull() {
        val backend = FakeGpuTimerBackend()
        val timer = GpuPassTimer(backend = backend, slotsPerPass = 4)
        timer.init(supportedCaps())

        assertTrue(timer.isEnabled)
        assertEquals(12, backend.generatedIds.size)

        // Issue 4 consecutive SCENE queries without marking any available yet.
        repeat(4) {
            timer.pollCompletedQueries()
            assertTrue(timer.beginPass(GpuPass.SCENE))
            timer.endPass(GpuPass.SCENE)
        }
        // All 4 query IDs must be distinct and none read before availability.
        assertEquals(4, backend.begunIds.toSet().size)
        assertTrue(backend.resultReads.isEmpty())

        // 5th frame while all 4 slots are still IN_FLIGHT -> skipped, never reuses unfinished slot!
        timer.pollCompletedQueries()
        assertFalse(timer.beginPass(GpuPass.SCENE))
        assertEquals(4, backend.begunIds.size)
        assertTrue(backend.resultReads.isEmpty())

        val fullSnap = timer.snapshot()
        assertEquals(1L, fullSnap.scene.skippedRingFullCount)
        assertEquals(1L, fullSnap.totalSkippedRingFullCount)
        assertEquals(GpuPassState.NO_SAMPLES, fullSnap.scene.state)
        assertNull(fullSnap.scene.p50Ms)

        // Complete the first query -> polling reads ONLY that query and frees its slot for reuse.
        // With default minSustainedSamples = 20, a single sample stays INSUFFICIENT_SAMPLES.
        val firstId = backend.begunIds[0]
        backend.availabilityById[firstId] = true
        backend.durationNanosById[firstId] = 4_250_000L // 4.25 ms
        timer.pollCompletedQueries()

        assertEquals(listOf(firstId), backend.resultReads)
        val afterOne = timer.snapshot()
        assertEquals(GpuPassState.INSUFFICIENT_SAMPLES, afterOne.scene.state)
        assertEquals(1, afterOne.scene.sampleCount)
        assertNull(afterOne.scene.p50Ms)
        assertNull(afterOne.scene.p95Ms)

        // Now the freed slot can be allocated again.
        assertTrue(timer.beginPass(GpuPass.SCENE))
        timer.endPass(GpuPass.SCENE)
        assertEquals(firstId, backend.begunIds.last())
    }

    @Test
    fun disjointEventInvalidatesAllInFlightQueriesAcrossPasses() {
        val backend = FakeGpuTimerBackend()
        val timer = GpuPassTimer(backend = backend, slotsPerPass = 4)
        timer.init(supportedCaps())

        // Frame 1: issue SCENE and COMPOSITE queries.
        assertTrue(timer.beginPass(GpuPass.SCENE))
        timer.endPass(GpuPass.SCENE)
        assertTrue(timer.beginPass(GpuPass.COMPOSITE))
        timer.endPass(GpuPass.COMPOSITE)

        val sceneId = backend.begunIds[0]
        val compId = backend.begunIds[1]
        backend.durationNanosById[sceneId] = 999_000_000L
        backend.durationNanosById[compId] = 888_000_000L

        // Frame 2: disjoint fires while both queries are still in flight (neither available yet).
        backend.disjointQueue.addLast(true)
        timer.pollCompletedQueries()
        assertTrue(backend.resultReads.isEmpty())

        // Frame 3: both queries become available -> must be discarded as disjoint, never read into stats.
        backend.availabilityById[sceneId] = true
        backend.availabilityById[compId] = true
        timer.pollCompletedQueries()

        assertTrue(backend.resultReads.isEmpty())
        val snap = timer.snapshot()
        assertEquals(1L, snap.disjointEventsCount)
        assertEquals(1L, snap.scene.disjointInvalidatedCount)
        assertEquals(1L, snap.composite.disjointInvalidatedCount)
        assertEquals(2L, snap.totalDisjointInvalidatedCount)
        assertEquals(0, snap.scene.sampleCount)
        assertEquals(0, snap.composite.sampleCount)
        assertNull(snap.scene.p50Ms)

        // Subsequent clean frames record normally once disjoint clears and reach MEASURED at 20 samples.
        repeat(GpuPassTimer.DEFAULT_MIN_SUSTAINED_SAMPLES) {
            completePassSample(timer, backend, GpuPass.SCENE, durationNanos = 3_500_000L)
        }

        val cleanSnap = timer.snapshot()
        assertEquals(GpuPassState.MEASURED, cleanSnap.scene.state)
        assertEquals(20, cleanSnap.scene.sampleCount)
        assertEquals(3.5, cleanSnap.scene.p50Ms!!, 1e-6)
    }

    @Test
    fun disjointDetectedAfterAvailabilityCheckStillInvalidatesQuery() {
        val backend = FakeGpuTimerBackend()
        val timer = GpuPassTimer(backend = backend, slotsPerPass = 4)
        timer.init(supportedCaps())

        assertTrue(timer.beginPass(GpuPass.SCENE))
        timer.endPass(GpuPass.SCENE)
        val id = backend.begunIds[0]
        backend.availabilityById[id] = true
        backend.durationNanosById[id] = 5_000_000L

        // Single post-availability disjoint check per poll cycle invalidates the retiring query.
        backend.disjointChecks = 0
        backend.disjointQueue.addLast(true)
        timer.pollCompletedQueries()

        assertEquals(1, backend.disjointChecks)
        assertTrue(backend.resultReads.isEmpty())
        val snap = timer.snapshot()
        assertEquals(1L, snap.disjointEventsCount)
        assertEquals(1L, snap.scene.disjointInvalidatedCount)
        assertEquals(0, snap.scene.sampleCount)
    }

    @Test
    fun bloomSkippedDistinguishedFromMeasuredZeroAndExcludedFromPercentiles() {
        val backend = FakeGpuTimerBackend()
        val timer = GpuPassTimer(backend = backend, slotsPerPass = 4)
        timer.init(supportedCaps())

        repeat(5) {
            timer.recordPassSkipped(GpuPass.BLOOM)
        }
        val snap = timer.snapshot()
        assertEquals(GpuPassState.SKIPPED, snap.bloom.state)
        assertEquals(0, snap.bloom.sampleCount)
        assertNull(snap.bloom.p50Ms)
        assertNull(snap.bloom.p95Ms)
        assertEquals(5L, snap.bloom.skippedDisabledFrames)
    }

    @Test
    fun saturated32BitQueryResultIsRejectedAsInvalid() {
        val backend = FakeGpuTimerBackend()
        val timer = GpuPassTimer(backend = backend, slotsPerPass = 4)
        timer.init(supportedCaps())

        assertTrue(timer.beginPass(GpuPass.SCENE))
        timer.endPass(GpuPass.SCENE)
        val id = backend.begunIds[0]
        backend.availabilityById[id] = true
        backend.durationNanosById[id] = 0xFFFF_FFFFL
        backend.saturatedById[id] = true
        timer.pollCompletedQueries()

        val snap = timer.snapshot()
        assertEquals(0, snap.scene.sampleCount)
        assertEquals(1L, snap.scene.invalidResultCount)
        assertEquals(1L, snap.totalInvalidResultCount)
        assertNull(snap.scene.p50Ms)
    }

    @Test
    fun unsupportedExtensionFallbackReportsUnavailableWithExplicitReason() {
        val backend = FakeGpuTimerBackend()
        val timer = GpuPassTimer(backend = backend, slotsPerPass = 4)
        timer.init(
            GpuTimerQuerySupport(
                extensionAdvertised = false,
                supported = false,
                counterBits = 0,
                unavailableReason = "Extension GL_EXT_disjoint_timer_query not advertised",
            ),
        )

        assertFalse(timer.isEnabled)
        assertTrue(backend.generatedIds.isEmpty())
        assertFalse(timer.beginPass(GpuPass.SCENE))

        val snap = timer.snapshot()
        assertFalse(snap.supported)
        assertFalse(snap.extensionAdvertised)
        assertEquals("Extension GL_EXT_disjoint_timer_query not advertised", snap.unavailableReason)
        assertEquals(GpuPassState.UNAVAILABLE, snap.scene.state)
        assertNull(snap.scene.p50Ms)
    }

    @Test
    fun runtimeGlErrorDisablesGpuTimingCleanlyAndDeletesQueries() {
        val backend = FakeGpuTimerBackend()
        val timer = GpuPassTimer(backend = backend, slotsPerPass = 4)
        timer.init(supportedCaps())

        assertTrue(timer.beginPass(GpuPass.SCENE))
        timer.endPass(GpuPass.SCENE)
        val id = backend.begunIds[0]
        backend.availabilityById[id] = true
        backend.resultError = 0x0502 // GL_INVALID_OPERATION

        timer.pollCompletedQueries()

        assertFalse(timer.isEnabled)
        assertEquals(12, backend.deletedIds.size)
        val snap = timer.snapshot()
        assertFalse(snap.supported)
        assertNotNull(snap.unavailableReason)
        assertTrue(snap.unavailableReason!!.contains("0x502"))
    }

    @Test
    fun contextLossClearsStateWithoutDeletingHandlesAndReleaseDeletesHandles() {
        val backend = FakeGpuTimerBackend()
        val timer = GpuPassTimer(backend = backend, slotsPerPass = 4)
        timer.init(supportedCaps())
        assertTrue(timer.beginPass(GpuPass.SCENE))
        timer.endPass(GpuPass.SCENE)

        // Context loss: must NOT call deleteQueries on dead context.
        timer.onContextLost()
        assertFalse(timer.isEnabled)
        assertTrue(backend.deletedIds.isEmpty())
        assertEquals("EGL context lost", timer.snapshot().unavailableReason)

        // Re-init on new context, then normal release -> MUST delete all 12 queries.
        timer.init(supportedCaps())
        assertTrue(timer.isEnabled)
        timer.release()
        assertFalse(timer.isEnabled)
        assertEquals(12, backend.deletedIds.size)
    }

    @Test
    fun glCapsProbeValidatesExtensionLifecycleAndCleansUpOnFailure() {
        // Missing extension -> fails immediately without calling GL.
        var anyGlCalled = false
        val missingRes = GlCaps.probeGpuTimerQuery(
            extensions = emptySet(),
            backend = object : GpuTimerProbeBackend {
                override fun getTimeElapsedCounterBits(): Pair<Int, Int> { anyGlCalled = true; return 64 to 0 }
                override fun queryGpuDisjoint(): Int { anyGlCalled = true; return 0 }
                override fun genSingleQuery(): Pair<Int, Int> { anyGlCalled = true; return 1 to 0 }
                override fun beginTimeElapsed(queryId: Int): Int { anyGlCalled = true; return 0 }
                override fun endTimeElapsed(): Int { anyGlCalled = true; return 0 }
                override fun queryResultAvailable(queryId: Int): Pair<Boolean, Int> { anyGlCalled = true; return false to 0 }
                override fun queryResultUiv(queryId: Int): Int { anyGlCalled = true; return 0 }
                override fun deleteSingleQuery(queryId: Int) { anyGlCalled = true }
                override fun drainErrors() { anyGlCalled = true }
            },
        )
        assertFalse(anyGlCalled)
        assertFalse(missingRes.extensionAdvertised)
        assertFalse(missingRes.supported)
        assertNotNull(missingRes.unavailableReason)

        // Counter bits == 0 -> rejected cleanly and errors drained.
        var drained = 0
        val zeroBitsRes = GlCaps.probeGpuTimerQuery(
            extensions = setOf(GlCaps.EXT_DISJOINT_TIMER_QUERY),
            backend = object : GpuTimerProbeBackend {
                override fun getTimeElapsedCounterBits(): Pair<Int, Int> = 0 to 0
                override fun queryGpuDisjoint(): Int = 0
                override fun genSingleQuery(): Pair<Int, Int> = 1 to 0
                override fun beginTimeElapsed(queryId: Int): Int = 0
                override fun endTimeElapsed(): Int = 0
                override fun queryResultAvailable(queryId: Int): Pair<Boolean, Int> = false to 0
                override fun queryResultUiv(queryId: Int): Int = 0
                override fun deleteSingleQuery(queryId: Int) = Unit
                override fun drainErrors() { drained++ }
            },
        )
        assertTrue(zeroBitsRes.extensionAdvertised)
        assertFalse(zeroBitsRes.supported)
        assertTrue(drained >= 2)

        // Full non-blocking lifecycle probe succeeds and deletes temporary query.
        var deletedId = 0
        var queriedResult = false
        val okRes = GlCaps.probeGpuTimerQuery(
            extensions = setOf(GlCaps.EXT_DISJOINT_TIMER_QUERY),
            backend = object : GpuTimerProbeBackend {
                override fun getTimeElapsedCounterBits(): Pair<Int, Int> = 64 to 0
                override fun queryGpuDisjoint(): Int = 0
                override fun genSingleQuery(): Pair<Int, Int> = 77 to 0
                override fun beginTimeElapsed(queryId: Int): Int = 0
                override fun endTimeElapsed(): Int = 0
                override fun queryResultAvailable(queryId: Int): Pair<Boolean, Int> = false to 0
                override fun queryResultUiv(queryId: Int): Int { queriedResult = true; return 0 }
                override fun deleteSingleQuery(queryId: Int) { deletedId = queryId }
                override fun drainErrors() = Unit
            },
        )
        assertTrue(okRes.supported)
        assertEquals(64, okRes.counterBits)
        assertNull(okRes.unavailableReason)
        assertEquals(77, deletedId)
        assertFalse("Probe must not read GL_QUERY_RESULT when GL_QUERY_RESULT_AVAILABLE is false", queriedResult)
    }

    private class FakeStickyGlesTimerCalls : GlesTimerCalls {
        val stickyErrorQueue = ArrayDeque<Int>()
        var nextId: Int = 10
        val deletedIds = mutableListOf<Int>()
        val availableById = mutableMapOf<Int, Boolean>()
        val durationNanosById = mutableMapOf<Int, Int>()
        var disjointValue: Int = 0

        var endQueryErrorToInject: Int = 0
        var getQueryObjectErrorToInject: Int = 0

        override fun glGenQueries(n: Int, ids: IntArray, offset: Int) {
            for (i in 0 until n) {
                ids[offset + i] = nextId++
            }
        }

        override fun glDeleteQueries(n: Int, ids: IntArray, offset: Int) {
            for (i in 0 until n) {
                deletedIds.add(ids[offset + i])
            }
        }

        override fun glBeginQuery(target: Int, id: Int) = Unit

        override fun glEndQuery(target: Int) {
            if (endQueryErrorToInject != 0) {
                stickyErrorQueue.addLast(endQueryErrorToInject)
            }
        }

        override fun glGetQueryObjectuiv(id: Int, pname: Int, params: IntArray, offset: Int) {
            if (getQueryObjectErrorToInject != 0) {
                stickyErrorQueue.addLast(getQueryObjectErrorToInject)
                return
            }
            if (pname == 0x8867) { // GL_QUERY_RESULT_AVAILABLE
                params[offset] = if (availableById[id] == true) 1 else 0
            } else {
                params[offset] = durationNanosById[id] ?: 0
            }
        }

        override fun glGetIntegerv(pname: Int, params: IntArray, offset: Int) {
            params[offset] = disjointValue
        }

        override fun glGetError(): Int {
            return if (stickyErrorQueue.isNotEmpty()) stickyErrorQueue.removeFirst() else 0
        }
    }

    @Test
    fun upstreamRenderingGlErrorBeforeEndPassIsPreservedForRendererAndDoesNotDisableTimer() {
        val gl = FakeStickyGlesTimerCalls()
        val observedUpstream = mutableListOf<Pair<Int, String>>()
        val backend = Gles30GpuTimerBackend(
            onUpstreamGlError = { code, boundary -> observedUpstream.add(code to boundary) },
            gl = gl,
        )
        val timer = GpuPassTimer(backend = backend, slotsPerPass = 4)
        timer.init(supportedCaps())

        assertTrue(timer.beginPass(GpuPass.SCENE))
        // Simulate an upstream rendering GL error generated by Scene pass draws before endPass().
        gl.stickyErrorQueue.addLast(0x0502) // GL_INVALID_OPERATION
        timer.endPass(GpuPass.SCENE)

        assertTrue("Timer must remain enabled when error came from upstream rendering", timer.isEnabled)
        assertEquals(1, observedUpstream.size)
        assertEquals(0x0502, observedUpstream[0].first)
        assertTrue(gl.deletedIds.isEmpty())

        // Query must still retire normally on the next poll.
        gl.availableById[10] = true
        gl.durationNanosById[10] = 3_000_000
        timer.pollCompletedQueries()
        assertTrue(timer.isEnabled)
        assertEquals(1, timer.snapshot().scene.sampleCount)
    }

    @Test
    fun upstreamRenderingGlErrorBeforeBeginPassAndPollIsForwardedWithoutFalseTimerFailure() {
        val gl = FakeStickyGlesTimerCalls()
        val observedUpstream = mutableListOf<Int>()
        val backend = Gles30GpuTimerBackend(
            onUpstreamGlError = { code, _ -> observedUpstream.add(code) },
            gl = gl,
        )
        val timer = GpuPassTimer(backend = backend, slotsPerPass = 4)

        // Sticky error left over before init().
        gl.stickyErrorQueue.addLast(0x0500) // GL_INVALID_ENUM
        timer.init(supportedCaps())
        assertTrue(timer.isEnabled)

        // Sticky error left over before pollCompletedQueries() and beginPass().
        gl.stickyErrorQueue.addLast(0x0501) // GL_INVALID_VALUE
        timer.pollCompletedQueries()
        gl.stickyErrorQueue.addLast(0x0505) // GL_OUT_OF_MEMORY
        assertTrue(timer.beginPass(GpuPass.SCENE))
        timer.endPass(GpuPass.SCENE)

        assertTrue(timer.isEnabled)
        assertEquals(listOf(0x0500, 0x0501, 0x0505), observedUpstream)
    }

    @Test
    fun genuineTimerGlErrorDisablesGpuTimingWithoutReportingFakeUpstreamRenderingError() {
        val gl = FakeStickyGlesTimerCalls()
        val observedUpstream = mutableListOf<Int>()
        val backend = Gles30GpuTimerBackend(
            onUpstreamGlError = { code, _ -> observedUpstream.add(code) },
            gl = gl,
        )
        val timer = GpuPassTimer(backend = backend, slotsPerPass = 4)
        timer.init(supportedCaps())

        assertTrue(timer.beginPass(GpuPass.SCENE))
        gl.endQueryErrorToInject = 0x0502 // Error generated genuinely by glEndQuery itself
        timer.endPass(GpuPass.SCENE)

        assertFalse("Genuine timer GL error must disable GPU timing", timer.isEnabled)
        assertTrue("Timer error must NOT be misreported as an upstream rendering error", observedUpstream.isEmpty())
        assertEquals(12, gl.deletedIds.size)
        assertTrue(timer.snapshot().unavailableReason!!.contains("0x502"))
    }

    @Test
    fun pollCompletedQueriesChecksDisjointOncePerCycleEvenWhenMultiplePassesRetire() {
        val backend = FakeGpuTimerBackend()
        val timer = GpuPassTimer(backend = backend, slotsPerPass = 4)
        timer.init(supportedCaps())

        // Issue SCENE, BLOOM, and COMPOSITE queries in one frame.
        assertTrue(timer.beginPass(GpuPass.SCENE))
        timer.endPass(GpuPass.SCENE)
        assertTrue(timer.beginPass(GpuPass.BLOOM))
        timer.endPass(GpuPass.BLOOM)
        assertTrue(timer.beginPass(GpuPass.COMPOSITE))
        timer.endPass(GpuPass.COMPOSITE)

        for (id in backend.begunIds) {
            backend.availabilityById[id] = true
            backend.durationNanosById[id] = 2_000_000L
        }

        backend.disjointChecks = 0
        timer.pollCompletedQueries()

        assertEquals(
            "Polling 3 retiring passes must issue only a single GL_GPU_DISJOINT_EXT check",
            1,
            backend.disjointChecks,
        )
        assertEquals(3, backend.resultReads.size)
    }

    @Test
    fun bloomMeasuredToSkippedTransitionClearsPreviousPercentilesAndSampleCount() {
        val backend = FakeGpuTimerBackend()
        val timer = GpuPassTimer(backend = backend, slotsPerPass = 4)
        timer.init(supportedCaps())

        // Collect 25 valid BLOOM samples -> enters MEASURED with non-null percentiles.
        repeat(25) { idx ->
            completePassSample(timer, backend, GpuPass.BLOOM, durationNanos = (idx + 1) * 100_000L)
        }
        val measured = timer.snapshot()
        assertEquals(GpuPassState.MEASURED, measured.bloom.state)
        assertEquals(25, measured.bloom.sampleCount)
        assertNotNull(measured.bloom.p50Ms)
        assertNotNull(measured.bloom.p95Ms)

        // Bloom disabled mid-session -> state becomes SKIPPED, previous percentiles & count cleared.
        timer.recordPassSkipped(GpuPass.BLOOM, recordInStats = true)
        val skipped = timer.snapshot()
        assertEquals(GpuPassState.SKIPPED, skipped.bloom.state)
        assertEquals(0, skipped.bloom.sampleCount)
        assertNull(skipped.bloom.p50Ms)
        assertNull(skipped.bloom.p95Ms)
        assertEquals(1L, skipped.bloom.skippedDisabledFrames)
    }

    @Test
    fun minimumSustainedSampleThresholdRequires20ValidSamplesAndExcludesDisjointAndInvalid() {
        val backend = FakeGpuTimerBackend()
        val timer = GpuPassTimer(backend = backend, slotsPerPass = 4)
        timer.init(supportedCaps())

        // 1 valid sample -> INSUFFICIENT_SAMPLES, null percentiles.
        completePassSample(timer, backend, GpuPass.SCENE, durationNanos = 1_000_000L)
        val atOne = timer.snapshot()
        assertEquals(20, atOne.minSustainedSamples)
        assertEquals(GpuPassState.INSUFFICIENT_SAMPLES, atOne.scene.state)
        assertEquals(1, atOne.scene.sampleCount)
        assertNull(atOne.scene.p50Ms)
        assertNull(atOne.scene.p95Ms)

        // Reach 19 valid samples (1..19 ms) plus 3 disjoint and 2 saturated results.
        for (ms in 2..19) {
            completePassSample(timer, backend, GpuPass.SCENE, durationNanos = ms * 1_000_000L)
        }
        repeat(3) {
            assertTrue(timer.beginPass(GpuPass.SCENE))
            timer.endPass(GpuPass.SCENE)
            val id = backend.begunIds.last()
            backend.availabilityById[id] = true
            backend.durationNanosById[id] = 50_000_000L
            backend.disjointQueue.addLast(true)
            timer.pollCompletedQueries()
        }
        repeat(2) {
            assertTrue(timer.beginPass(GpuPass.SCENE))
            timer.endPass(GpuPass.SCENE)
            val id = backend.begunIds.last()
            backend.availabilityById[id] = true
            backend.durationNanosById[id] = 0xFFFF_FFFFL
            backend.saturatedById[id] = true
            timer.pollCompletedQueries()
            backend.saturatedById[id] = false
        }

        val atNineteen = timer.snapshot()
        assertEquals(GpuPassState.INSUFFICIENT_SAMPLES, atNineteen.scene.state)
        assertEquals(19, atNineteen.scene.sampleCount)
        assertNull(atNineteen.scene.p50Ms)
        assertNull(atNineteen.scene.p95Ms)
        assertEquals(3L, atNineteen.scene.disjointInvalidatedCount)
        assertEquals(2L, atNineteen.scene.invalidResultCount)

        // 20th valid sample unlocks MEASURED percentiles: 1..20 ms -> p50=10.0, p95=19.0.
        completePassSample(timer, backend, GpuPass.SCENE, durationNanos = 20_000_000L)
        val atTwenty = timer.snapshot()
        assertEquals(GpuPassState.MEASURED, atTwenty.scene.state)
        assertEquals(20, atTwenty.scene.sampleCount)
        assertEquals(10.0, atTwenty.scene.p50Ms!!, 1e-6)
        assertEquals(19.0, atTwenty.scene.p95Ms!!, 1e-6)
    }

    @Test
    fun warmupAuxiliaryCountersStaySeparateFromSustainedAndLifetimeCounters() {
        val backend = FakeGpuTimerBackend()
        val timer = GpuPassTimer(backend = backend, slotsPerPass = 2)
        timer.init(supportedCaps())

        // Warm-up ring-full skip (2 slots in flight, 3rd skipped with recordInStats = false).
        assertTrue(timer.beginPass(GpuPass.SCENE, recordInStats = false))
        timer.endPass(GpuPass.SCENE)
        assertTrue(timer.beginPass(GpuPass.SCENE, recordInStats = false))
        timer.endPass(GpuPass.SCENE)
        assertFalse(timer.beginPass(GpuPass.SCENE, recordInStats = false))

        // Warm-up disjoint invalidates both in-flight warm-up queries.
        for (id in backend.begunIds) {
            backend.availabilityById[id] = true
            backend.durationNanosById[id] = 2_000_000L
        }
        backend.disjointQueue.addLast(true)
        timer.pollCompletedQueries(isSustainedPhase = false)

        // Warm-up saturated result and warm-up Bloom skipped-disabled frame.
        assertTrue(timer.beginPass(GpuPass.SCENE, recordInStats = false))
        timer.endPass(GpuPass.SCENE)
        val satId = backend.begunIds.last()
        backend.availabilityById[satId] = true
        backend.durationNanosById[satId] = 0xFFFF_FFFFL
        backend.saturatedById[satId] = true
        timer.pollCompletedQueries(isSustainedPhase = false)
        backend.saturatedById[satId] = false

        timer.recordPassSkipped(GpuPass.BLOOM, recordInStats = false)

        val warmupSnap = timer.snapshot()
        // Sustained counters MUST remain zero after warm-up-only events.
        assertEquals(0L, warmupSnap.disjointEventsCount)
        assertEquals(0L, warmupSnap.totalDisjointInvalidatedCount)
        assertEquals(0L, warmupSnap.totalSkippedRingFullCount)
        assertEquals(0L, warmupSnap.totalInvalidResultCount)
        assertEquals(0L, warmupSnap.bloom.skippedDisabledFrames)

        // Warm-up and lifetime counters capture the warm-up activity explicitly.
        assertEquals(1L, warmupSnap.warmupDisjointEventsCount)
        assertEquals(2L, warmupSnap.totalWarmupDisjointInvalidatedCount)
        assertEquals(1L, warmupSnap.totalWarmupSkippedRingFullCount)
        assertEquals(1L, warmupSnap.totalWarmupInvalidResultCount)
        assertEquals(1L, warmupSnap.bloom.warmupSkippedDisabledFrames)
        assertEquals(1L, warmupSnap.lifetimeDisjointEventsCount)

        // resetStats() clears sustained & warm-up session counters while preserving lifetimeDisjointEventsCount.
        timer.resetStats()
        val afterReset = timer.snapshot()
        assertEquals(0L, afterReset.disjointEventsCount)
        assertEquals(0L, afterReset.warmupDisjointEventsCount)
        assertEquals(0L, afterReset.totalWarmupSkippedRingFullCount)
        assertEquals(1L, afterReset.lifetimeDisjointEventsCount)
    }

    @Test
    fun skippedBloomDiscardsPreSkipInFlightQuerySoItCannotContaminateReEnabledWindow() {
        val backend = FakeGpuTimerBackend()
        val timer = GpuPassTimer(backend = backend, slotsPerPass = 4)
        timer.init(supportedCaps())

        // 1. Issue an in-flight Bloom query with an outlier duration before skipping.
        assertTrue(timer.beginPass(GpuPass.BLOOM, recordInStats = true))
        timer.endPass(GpuPass.BLOOM)
        val staleId = backend.begunIds.last()
        backend.durationNanosById[staleId] = 99_000_000L

        // 2. Skip the Bloom pass while the pre-skip query is still in flight.
        timer.recordPassSkipped(GpuPass.BLOOM, recordInStats = true)
        assertEquals(GpuPassState.SKIPPED, timer.snapshot().bloom.state)

        // 3. Re-enable Bloom with a fresh query.
        assertTrue(timer.beginPass(GpuPass.BLOOM, recordInStats = true))
        timer.endPass(GpuPass.BLOOM)
        val freshId = backend.begunIds.last()
        backend.durationNanosById[freshId] = 1_500_000L

        // 4. Retire the old pre-skip query (with a disjoint event firing concurrently):
        // it must be silently freed without reading GL_QUERY_RESULT or polluting windows/counters.
        backend.availabilityById[staleId] = true
        backend.disjointQueue.addLast(true)
        timer.pollCompletedQueries(isSustainedPhase = true)

        assertFalse("Discarded pre-skip query must not be read via GL_QUERY_RESULT", staleId in backend.resultReads)
        val afterStaleRetire = timer.snapshot()
        assertEquals(0, afterStaleRetire.bloom.sampleCount)
        assertEquals(0L, afterStaleRetire.bloom.invalidResultCount)
        assertEquals(0L, afterStaleRetire.bloom.warmupInvalidResultCount)
        assertEquals(0L, afterStaleRetire.bloom.disjointInvalidatedCount)
        assertEquals(0L, afterStaleRetire.bloom.warmupDisjointInvalidatedCount)
        assertEquals(1L, afterStaleRetire.bloom.skippedDisabledFrames)

        // Now retire the fresh query (invalidated by the disjoint that fired while it was active).
        backend.availabilityById[freshId] = true
        timer.pollCompletedQueries(isSustainedPhase = true)
        assertEquals(1L, timer.snapshot().bloom.disjointInvalidatedCount)
        assertEquals(0, timer.snapshot().bloom.sampleCount)

        // 5. Repeat with a clean pre-skip query (no disjoint) to verify normal post-skip recovery.
        assertTrue(timer.beginPass(GpuPass.BLOOM, recordInStats = true))
        timer.endPass(GpuPass.BLOOM)
        val staleCleanId = backend.begunIds.last()
        backend.durationNanosById[staleCleanId] = 88_000_000L

        timer.recordPassSkipped(GpuPass.BLOOM, recordInStats = true)

        assertTrue(timer.beginPass(GpuPass.BLOOM, recordInStats = true))
        timer.endPass(GpuPass.BLOOM)
        val firstValidAfterSkip = backend.begunIds.last()
        backend.durationNanosById[firstValidAfterSkip] = 1_500_000L

        backend.availabilityById[staleCleanId] = true
        timer.pollCompletedQueries(isSustainedPhase = true)
        assertFalse(staleCleanId in backend.resultReads)
        assertEquals(0, timer.snapshot().bloom.sampleCount)

        backend.availabilityById[firstValidAfterSkip] = true
        timer.pollCompletedQueries(isSustainedPhase = true)
        assertEquals(1, timer.snapshot().bloom.sampleCount)

        // 6. Complete 19 more valid 1.5 ms samples -> MEASURED with p50/p95 == 1.5 ms (zero contamination).
        repeat(GpuPassTimer.DEFAULT_MIN_SUSTAINED_SAMPLES - 1) {
            completePassSample(timer, backend, GpuPass.BLOOM, durationNanos = 1_500_000L)
        }
        val measured = timer.snapshot().bloom
        assertEquals(GpuPassState.MEASURED, measured.state)
        assertEquals(20, measured.sampleCount)
        assertEquals(1.5, measured.p50Ms!!, 1e-6)
        assertEquals(1.5, measured.p95Ms!!, 1e-6)
    }

    @Test
    fun warmupOnlyDisjointOnFirstSustainedPollAttributesToWarmupPopulation() {
        val backend = FakeGpuTimerBackend()
        val timer = GpuPassTimer(backend = backend, slotsPerPass = 4)
        timer.init(supportedCaps())

        assertTrue(timer.beginPass(GpuPass.SCENE, recordInStats = false))
        timer.endPass(GpuPass.SCENE)
        val sceneId = backend.begunIds.last()
        assertTrue(timer.beginPass(GpuPass.COMPOSITE, recordInStats = false))
        timer.endPass(GpuPass.COMPOSITE)
        val compId = backend.begunIds.last()

        backend.availabilityById[sceneId] = true
        backend.availabilityById[compId] = true
        backend.disjointQueue.addLast(true)

        // First sustained poll cycle (e.g., frame 61) while only warm-up queries are in flight.
        timer.pollCompletedQueries(isSustainedPhase = true)

        val snap = timer.snapshot()
        assertEquals(1L, snap.lifetimeDisjointEventsCount)
        assertEquals(1L, snap.warmupDisjointEventsCount)
        assertEquals(0L, snap.disjointEventsCount)
        assertEquals(2L, snap.totalWarmupDisjointInvalidatedCount)
        assertEquals(0L, snap.totalDisjointInvalidatedCount)
        assertTrue(backend.resultReads.isEmpty())
    }

    @Test
    fun sustainedOnlyDisjointAttributesToSustainedPopulation() {
        val backend = FakeGpuTimerBackend()
        val timer = GpuPassTimer(backend = backend, slotsPerPass = 4)
        timer.init(supportedCaps())

        assertTrue(timer.beginPass(GpuPass.SCENE, recordInStats = true))
        timer.endPass(GpuPass.SCENE)
        val sceneId = backend.begunIds.last()
        assertTrue(timer.beginPass(GpuPass.BLOOM, recordInStats = true))
        timer.endPass(GpuPass.BLOOM)
        val bloomId = backend.begunIds.last()

        backend.availabilityById[sceneId] = true
        backend.availabilityById[bloomId] = true
        backend.disjointQueue.addLast(true)
        timer.pollCompletedQueries(isSustainedPhase = true)

        val snap = timer.snapshot()
        assertEquals(1L, snap.lifetimeDisjointEventsCount)
        assertEquals(1L, snap.disjointEventsCount)
        assertEquals(0L, snap.warmupDisjointEventsCount)
        assertEquals(2L, snap.totalDisjointInvalidatedCount)
        assertEquals(0L, snap.totalWarmupDisjointInvalidatedCount)
        assertTrue(backend.resultReads.isEmpty())
    }

    @Test
    fun mixedWarmupAndSustainedDisjointCountsOneEventAndSeparatesInvalidatedSlots() {
        val backend = FakeGpuTimerBackend()
        val timer = GpuPassTimer(backend = backend, slotsPerPass = 4)
        timer.init(supportedCaps())

        assertTrue(timer.beginPass(GpuPass.SCENE, recordInStats = false))
        timer.endPass(GpuPass.SCENE)
        val warmupSceneId = backend.begunIds.last()

        assertTrue(timer.beginPass(GpuPass.BLOOM, recordInStats = true))
        timer.endPass(GpuPass.BLOOM)
        val sustainedBloomId = backend.begunIds.last()

        assertTrue(timer.beginPass(GpuPass.COMPOSITE, recordInStats = true))
        timer.endPass(GpuPass.COMPOSITE)
        val sustainedCompId = backend.begunIds.last()

        backend.availabilityById[warmupSceneId] = true
        backend.availabilityById[sustainedBloomId] = true
        backend.availabilityById[sustainedCompId] = true
        backend.disjointQueue.addLast(true)
        timer.pollCompletedQueries(isSustainedPhase = true)

        val snap = timer.snapshot()
        // Single physical event counted once (attributed to sustained since sustained slots were affected).
        assertEquals(1L, snap.lifetimeDisjointEventsCount)
        assertEquals(1L, snap.disjointEventsCount)
        assertEquals(0L, snap.warmupDisjointEventsCount)
        // Invalidated query-slot counts match each affected population exactly.
        assertEquals(1L, snap.totalWarmupDisjointInvalidatedCount)
        assertEquals(2L, snap.totalDisjointInvalidatedCount)
        assertTrue(backend.resultReads.isEmpty())
    }
}

