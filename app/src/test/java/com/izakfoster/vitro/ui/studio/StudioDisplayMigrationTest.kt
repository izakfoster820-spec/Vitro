package com.izakfoster.vitro.ui.studio

import com.izakfoster.vitro.gl.AndroidDisplayRefreshRateSource
import com.izakfoster.vitro.gl.RenderInstrumentationSession
import com.izakfoster.vitro.gl.TierProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StudioDisplayMigrationTest {

    @Test
    fun singleDisplayInitializationDoesNotTriggerSpuriousRefresh() {
        var refreshRequests = 0
        val tracker = ActiveDisplayIdTracker(
            initialDisplayId = 0,
            onDisplayChanged = { refreshRequests++ },
        )
        val source = AndroidDisplayRefreshRateSource(
            displayManager = null,
            displayIdProvider = tracker::currentDisplayId,
            refreshRateForDisplayId = { id -> if (id == 0) 60f else null },
        )
        val sync = PreviewSurfaceDisplaySync(
            readViewDisplayId = { 0 },
            onDisplayChanged = { id -> tracker.updateDisplayId(id) },
        )

        assertEquals(0, tracker.currentDisplayId())
        assertEquals(60f, source.currentRefreshRateHz()!!, 1e-4f)

        sync.onViewAttached()
        sync.onResume {}
        sync.onSurfaceCreated {}
        sync.onSurfaceChanged {}

        assertEquals(0, tracker.currentDisplayId())
        assertEquals(0, refreshRequests)
    }

    @Test
    fun displayMigrationUpdatesActiveDisplayIdAndDeduplicatesRepeatedNotifications() {
        var refreshRequests = 0
        val ratesByDisplay = mapOf(0 to 60f, 2 to 120f)
        val tracker = ActiveDisplayIdTracker(
            initialDisplayId = 0,
            onDisplayChanged = { refreshRequests++ },
        )
        val source = AndroidDisplayRefreshRateSource(
            displayManager = null,
            displayIdProvider = tracker::currentDisplayId,
            refreshRateForDisplayId = ratesByDisplay::get,
        )

        assertEquals(60f, source.currentRefreshRateHz()!!, 1e-4f)

        // Display A (0) -> Display B (2) updates active ID and requests one refresh.
        assertTrue(tracker.updateDisplayId(2))
        assertEquals(2, tracker.currentDisplayId())
        assertEquals(1, refreshRequests)
        assertEquals(120f, source.currentRefreshRateHz()!!, 1e-4f)

        // Repeated notifications for Display B (2) must not trigger duplicate refreshes.
        assertFalse(tracker.updateDisplayId(2))
        assertFalse(tracker.updateDisplayId(2))
        assertEquals(2, tracker.currentDisplayId())
        assertEquals(1, refreshRequests)

        // Display B (2) -> Display A (0) refreshes once more.
        assertTrue(tracker.updateDisplayId(0))
        assertEquals(0, tracker.currentDisplayId())
        assertEquals(2, refreshRequests)
        assertEquals(60f, source.currentRefreshRateHz()!!, 1e-4f)
    }

    @Test
    fun resumeAfterDisplayMigrationRefreshesDisplayIdBeforeOpeningGate() {
        var currentViewDisplayId: Int? = 0
        val ratesByDisplay = mapOf(0 to 60f, 2 to 120f)
        val events = mutableListOf<String>()
        lateinit var source: AndroidDisplayRefreshRateSource
        val session = RenderInstrumentationSession()
        session.setFpsCap(120)

        val tracker = ActiveDisplayIdTracker(
            initialDisplayId = 0,
            onDisplayChanged = {
                val hz = source.currentRefreshRateHz()
                session.updatePhysicalDisplayHz(hz)
                events.add("refresh:${hz?.toInt()}")
            },
        )
        source = AndroidDisplayRefreshRateSource(
            displayManager = null,
            displayIdProvider = tracker::currentDisplayId,
            refreshRateForDisplayId = ratesByDisplay::get,
        )
        session.updatePhysicalDisplayHz(source.currentRefreshRateHz())
        assertEquals(60f, session.physicalDisplayHz, 1e-4f)

        val sync = PreviewSurfaceDisplaySync(
            readViewDisplayId = { currentViewDisplayId },
            onDisplayChanged = { id -> tracker.updateDisplayId(id) },
        )

        // Activity pauses on Display 0 and resumes on Display 2 without recreation.
        currentViewDisplayId = 2
        sync.onResume { resumed ->
            events.add("resume:$resumed:display=${tracker.currentDisplayId()}:hz=${source.currentRefreshRateHz()?.toInt()}")
        }

        assertEquals(2, tracker.currentDisplayId())
        assertEquals(120f, session.physicalDisplayHz, 1e-4f)
        assertEquals(120f, session.effectiveTargetFps, 1e-4f)
        assertEquals(
            listOf("refresh:120", "resume:true:display=2:hz=120"),
            events,
        )
    }

    @Test
    fun surfaceCallbacksAfterMigrationRefreshDisplayIdBeforeAttachAndResize() {
        var currentViewDisplayId: Int? = 0
        val ratesByDisplay = mapOf(0 to 60f, 2 to 120f, 3 to 90f)
        val events = mutableListOf<String>()
        var refreshRequests = 0

        val tracker = ActiveDisplayIdTracker(
            initialDisplayId = 0,
            onDisplayChanged = {
                refreshRequests++
                events.add("refresh")
            },
        )
        val source = AndroidDisplayRefreshRateSource(
            displayManager = null,
            displayIdProvider = tracker::currentDisplayId,
            refreshRateForDisplayId = ratesByDisplay::get,
        )
        val sync = PreviewSurfaceDisplaySync(
            readViewDisplayId = { currentViewDisplayId },
            onDisplayChanged = { id -> tracker.updateDisplayId(id) },
        )

        // Initial surface creation on Display 0: no spurious refresh.
        sync.onSurfaceCreated {
            events.add("attach:${tracker.currentDisplayId()}")
        }
        assertEquals(0, refreshRequests)
        assertEquals(listOf("attach:0"), events)

        // Host display changes to Display 2 while Surface stays alive -> surface.onChanged refreshes first.
        currentViewDisplayId = 2
        sync.onSurfaceChanged {
            events.add("resize:${tracker.currentDisplayId()}:${source.currentRefreshRateHz()?.toInt()}")
        }
        assertEquals(1, refreshRequests)
        assertEquals(listOf("attach:0", "refresh", "resize:2:120"), events)

        // Subsequent resize on same Display 2 must not trigger a duplicate refresh.
        sync.onSurfaceChanged {
            events.add("resize:${tracker.currentDisplayId()}")
        }
        assertEquals(1, refreshRequests)

        // Surface recreated on Display 3 -> onSurface refreshes before attach.
        currentViewDisplayId = 3
        sync.onSurfaceCreated {
            events.add("attach:${tracker.currentDisplayId()}:${source.currentRefreshRateHz()?.toInt()}")
        }
        assertEquals(2, refreshRequests)
        assertEquals("attach:3:90", events.last())
    }

    @Test
    fun attachedViewDisplayIsAuthoritativeOverStaleContextDisplay() {
        // Attached view display wins over stale context display.
        assertEquals(
            2,
            resolveAuthoritativeDisplayId(
                attachedViewDisplayId = 2,
                isViewAttached = true,
                contextDisplayId = 0,
            ),
        )

        // Attached view with null display must not fall back to potentially stale context display.
        assertNull(
            resolveAuthoritativeDisplayId(
                attachedViewDisplayId = null,
                isViewAttached = true,
                contextDisplayId = 0,
            ),
        )

        // Pre-attach composition may use context display if available, or null if unavailable.
        assertEquals(
            2,
            resolveAuthoritativeDisplayId(
                attachedViewDisplayId = null,
                isViewAttached = false,
                contextDisplayId = 2,
            ),
        )
        assertNull(
            resolveAuthoritativeDisplayId(
                attachedViewDisplayId = null,
                isViewAttached = false,
                contextDisplayId = null,
            ),
        )
    }

    @Test
    fun refreshRateSourceReadsUpdatedDisplayIdAndFallsBackToDefaultWhenMissing() {
        var displayId = 0
        val rates = mutableMapOf(0 to 60f, 2 to 120f)
        val source = AndroidDisplayRefreshRateSource(
            displayManager = null,
            displayIdProvider = { displayId },
            refreshRateForDisplayId = rates::get,
        )

        assertEquals(60f, source.currentRefreshRateHz()!!, 1e-4f)

        displayId = 2
        assertEquals(120f, source.currentRefreshRateHz()!!, 1e-4f)

        // Removed/unlisted display ID falls back to DEFAULT_DISPLAY (0).
        displayId = 99
        assertEquals(60f, source.currentRefreshRateHz()!!, 1e-4f)

        // Invalid/non-positive refresh rate returns null so instrumentation uses explicit fallback.
        rates[2] = 0f
        displayId = 2
        assertNull(source.currentRefreshRateHz())

        // Identical-config display migration (60 Hz -> 120 Hz) updates physicalDisplayHz while preserving BALANCED 60 FPS target.
        rates[2] = 120f
        val session = RenderInstrumentationSession()
        session.setTier(TierProfile.BALANCED)
        displayId = 0
        session.updatePhysicalDisplayHz(source.currentRefreshRateHz())
        assertEquals(60f, session.physicalDisplayHz, 1e-4f)
        assertEquals(60f, session.effectiveTargetFps, 1e-4f)

        displayId = 2
        assertTrue(session.updatePhysicalDisplayHz(source.currentRefreshRateHz()))
        assertEquals(120f, session.physicalDisplayHz, 1e-4f)
        assertEquals(60f, session.effectiveTargetFps, 1e-4f)
    }
}
