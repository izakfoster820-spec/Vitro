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
        val firstId = backend.begunIds[0]
        backend.availabilityById[firstId] = true
        backend.durationNanosById[firstId] = 4_250_000L // 4.25 ms
        timer.pollCompletedQueries()

        assertEquals(listOf(firstId), backend.resultReads)
        val afterOne = timer.snapshot()
        assertEquals(GpuPassState.MEASURED, afterOne.scene.state)
        assertEquals(1, afterOne.scene.sampleCount)
        assertEquals(4.25, afterOne.scene.p50Ms!!, 1e-6)
        assertEquals(4.25, afterOne.scene.p95Ms!!, 1e-6)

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

        // Subsequent clean frame records normally once disjoint clears.
        assertTrue(timer.beginPass(GpuPass.SCENE))
        timer.endPass(GpuPass.SCENE)
        val cleanId = backend.begunIds.last()
        backend.availabilityById[cleanId] = true
        backend.durationNanosById[cleanId] = 3_500_000L
        timer.pollCompletedQueries()

        val cleanSnap = timer.snapshot()
        assertEquals(1, cleanSnap.scene.sampleCount)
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

        // Start-of-poll disjoint check = false, post-availability disjoint check = true.
        backend.disjointQueue.addLast(false)
        backend.disjointQueue.addLast(true)
        timer.pollCompletedQueries()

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
}
