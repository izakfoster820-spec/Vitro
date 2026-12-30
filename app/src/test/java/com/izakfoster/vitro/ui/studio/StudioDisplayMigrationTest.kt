package com.izakfoster.vitro.ui.studio

import com.izakfoster.vitro.gl.AndroidDisplayRefreshRateSource
import com.izakfoster.vitro.gl.RenderInstrumentationSession
import com.izakfoster.vitro.gl.TierProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM unit tests for Studio display-ID tracking, stale-callback suppression, lifecycle
 * ordering, and refresh-rate lookup.
 *
 * Runtime boundary: these tests exercise the extracted Kotlin state machines and event handlers
 * directly on the JVM. Whether a specific Android OS build or windowing mode dispatches
 * `OnAttachStateChangeListener`, `DisplayManager.DisplayListener`,
 * `ViewTreeObserver.OnWindowFocusChangeListener`, `OnConfigurationChangedProvider`,
 * `LifecycleResumeEffect`, or `SurfaceHolder.Callback` on a real display transition requires
 * Android-runtime / physical multi-display hardware verification.
 */
class StudioDisplayMigrationTest {

    @Test
    fun singleDisplayInitializationDoesNotTriggerSpuriousRefresh() {
        var refreshRequests = 0
        var contextLookups = 0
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
            readInitialContextDisplayId = {
                contextLookups++
                0
            },
        )

        assertEquals(0, tracker.currentDisplayId())
        assertEquals(60f, source.currentRefreshRateHz()!!, 1e-4f)

        sync.onStart(isViewAttached = true)
        sync.onViewAttached()
        sync.onResume {}
        sync.onSurfaceCreated {}
        sync.onSurfaceChanged {}

        assertEquals(0, tracker.currentDisplayId())
        assertEquals(0, refreshRequests)
        assertEquals(0, contextLookups)
    }

    @Test
    fun initialDisplaySetupOnNewViewUsesContextDisplayBeforeAttachmentThenViewDisplay() {
        var viewDisplayId: Int? = null
        var refreshRequests = 0
        var contextLookups = 0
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
        val sync = PreviewSurfaceDisplaySync(
            readViewDisplayId = { viewDisplayId },
            onDisplayChanged = { id -> tracker.updateDisplayId(id) },
            readInitialContextDisplayId = {
                contextLookups++
                2
            },
        )

        // Newly created Activity/View on Display 2 before first attachment uses context display once.
        sync.onStart(isViewAttached = false)
        assertEquals(2, tracker.currentDisplayId())
        assertEquals(1, refreshRequests)
        assertEquals(1, contextLookups)
        assertEquals(120f, source.currentRefreshRateHz()!!, 1e-4f)

        // When the View subsequently attaches on Display 2, the ID is deduplicated with no extra refresh.
        viewDisplayId = 2
        sync.onViewAttached()
        assertEquals(2, tracker.currentDisplayId())
        assertEquals(1, refreshRequests)
        assertEquals(1, contextLookups)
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
    fun temporaryNullDisplayDuringDetachPreservesLastValidIdUntilReattachedOnNewDisplay() {
        var viewDisplayId: Int? = 2
        var refreshRequests = 0
        val ratesByDisplay = mapOf(0 to 60f, 2 to 120f, 3 to 90f)
        val tracker = ActiveDisplayIdTracker(
            initialDisplayId = 0,
            onDisplayChanged = { refreshRequests++ },
        )
        val source = AndroidDisplayRefreshRateSource(
            displayManager = null,
            displayIdProvider = tracker::currentDisplayId,
            refreshRateForDisplayId = ratesByDisplay::get,
        )
        val sync = PreviewSurfaceDisplaySync(
            readViewDisplayId = { viewDisplayId },
            onDisplayChanged = { id -> tracker.updateDisplayId(id) },
            readInitialContextDisplayId = { 0 },
        )

        sync.onStart(isViewAttached = true)
        assertEquals(2, tracker.currentDisplayId())
        assertEquals(1, refreshRequests)
        assertEquals(120f, source.currentRefreshRateHz()!!, 1e-4f)

        // Detach leaves view.display == null temporarily; last valid ID (2) must stay intact.
        viewDisplayId = null
        sync.onViewDetached()
        sync.syncFromViewDisplay()
        sync.onDisplayTopologyEvent()
        sync.onWindowFocusChanged()
        sync.onConfigurationChanged()
        assertEquals(2, tracker.currentDisplayId())
        assertEquals(1, refreshRequests)
        assertEquals(120f, source.currentRefreshRateHz()!!, 1e-4f)

        // Reattach on Display 3 updates active ID once to 3.
        viewDisplayId = 3
        sync.onViewAttached()
        assertEquals(3, tracker.currentDisplayId())
        assertEquals(2, refreshRequests)
        assertEquals(90f, source.currentRefreshRateHz()!!, 1e-4f)
    }

    @Test
    fun detachWithStaleContextDisplayNeverOverwritesActiveDisplayId() {
        var viewDisplayId: Int? = 2
        var contextLookups = 0
        var refreshRequests = 0
        val tracker = ActiveDisplayIdTracker(
            initialDisplayId = 2,
            onDisplayChanged = { refreshRequests++ },
        )
        val sync = PreviewSurfaceDisplaySync(
            readViewDisplayId = { viewDisplayId },
            onDisplayChanged = { id -> tracker.updateDisplayId(id) },
            readInitialContextDisplayId = {
                contextLookups++
                0 // Stale context.display pointing at Display 0
            },
        )

        // Authoritative view display 2 is observed while attached.
        sync.onStart(isViewAttached = true)
        assertEquals(2, tracker.currentDisplayId())
        assertEquals(0, refreshRequests)
        assertEquals(0, contextLookups)

        // View detaches (isViewAttached == false, view.display == null); stale context.display must never be read.
        viewDisplayId = null
        sync.onViewDetached()
        sync.onStart(isViewAttached = false)
        sync.onConfigurationChanged()
        sync.onResume {}

        assertEquals(2, tracker.currentDisplayId())
        assertEquals(0, refreshRequests)
        assertEquals(0, contextLookups)
    }

    @Test
    fun delayedStaleCallbackFromPriorGenerationOrDisposedSyncCannotOverwriteNewerDisplayId() {
        var refreshRequests = 0
        val tracker = ActiveDisplayIdTracker(
            initialDisplayId = 0,
            onDisplayChanged = { refreshRequests++ },
        )

        // Generation 1 (prior Activity/View on Display 0).
        val gen1 = tracker.nextGeneration()
        val syncGen1 = PreviewSurfaceDisplaySync(
            readViewDisplayId = { 0 },
            onDisplayChanged = { id -> tracker.updateDisplayId(id, generation = gen1) },
        )
        syncGen1.onStart(isViewAttached = true)
        assertEquals(0, tracker.currentDisplayId())
        assertEquals(0, refreshRequests)

        // Generation 2 (recreated Activity/View on Display 2).
        val gen2 = tracker.nextGeneration()
        val syncGen2 = PreviewSurfaceDisplaySync(
            readViewDisplayId = { 2 },
            onDisplayChanged = { id -> tracker.updateDisplayId(id, generation = gen2) },
        )
        syncGen2.onStart(isViewAttached = true)
        assertEquals(2, tracker.currentDisplayId())
        assertEquals(1, refreshRequests)

        // Delayed callback from Generation 1 before disposal must be rejected by generation guard.
        assertFalse(tracker.updateDisplayId(0, generation = gen1))
        syncGen1.onViewAttached()
        syncGen1.onDisplayTopologyEvent()
        syncGen1.onWindowFocusChanged()
        syncGen1.onConfigurationChanged()
        assertEquals(2, tracker.currentDisplayId())
        assertEquals(1, refreshRequests)

        // Disposed sync must ignore all subsequent callbacks even with a new display ID.
        var postDisposeEmits = 0
        val disposableSync = PreviewSurfaceDisplaySync(
            readViewDisplayId = { 3 },
            onDisplayChanged = { postDisposeEmits++ },
        )
        disposableSync.dispose()
        disposableSync.onStart(isViewAttached = false)
        disposableSync.onViewAttached()
        disposableSync.onDisplayTopologyEvent()
        disposableSync.onWindowFocusChanged()
        disposableSync.onConfigurationChanged()
        disposableSync.syncFromViewDisplay()
        assertEquals(0, postDisposeEmits)
    }

    @Test
    fun inPlaceLiveDisplayMigrationEventsUpdateDisplayIdWhileResumedAndSurfaceAlive() {
        var viewDisplayId: Int? = 0
        val ratesByDisplay = mapOf(0 to 60f, 2 to 120f, 3 to 90f)
        var refreshRequests = 0
        lateinit var source: AndroidDisplayRefreshRateSource
        val session = RenderInstrumentationSession()
        session.setFpsCap(120)

        val tracker = ActiveDisplayIdTracker(
            initialDisplayId = 0,
            onDisplayChanged = {
                refreshRequests++
                session.updatePhysicalDisplayHz(source.currentRefreshRateHz())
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
            readViewDisplayId = { viewDisplayId },
            onDisplayChanged = { id -> tracker.updateDisplayId(id) },
        )
        sync.onStart(isViewAttached = true)
        assertEquals(0, refreshRequests)

        // Activity remains RESUMED and Surface stays alive with unchanged dimensions/format:
        // 1) Display topology/state change (DisplayManager.DisplayListener) observes Display 2.
        viewDisplayId = 2
        sync.onDisplayTopologyEvent()
        assertEquals(2, tracker.currentDisplayId())
        assertEquals(1, refreshRequests)
        assertEquals(120f, session.physicalDisplayHz, 1e-4f)
        assertEquals(120f, session.effectiveTargetFps, 1e-4f)

        // Duplicate topology event on same display does not trigger another refresh.
        sync.onDisplayTopologyEvent()
        assertEquals(1, refreshRequests)

        // 2) Window focus change (ViewTreeObserver.OnWindowFocusChangeListener) observes Display 3.
        viewDisplayId = 3
        sync.onWindowFocusChanged()
        assertEquals(3, tracker.currentDisplayId())
        assertEquals(2, refreshRequests)
        assertEquals(90f, session.physicalDisplayHz, 1e-4f)
        assertEquals(90f, session.effectiveTargetFps, 1e-4f)

        // 3) Non-recreating configuration change (OnConfigurationChangedProvider) observes Display 0.
        viewDisplayId = 0
        sync.onConfigurationChanged()
        assertEquals(0, tracker.currentDisplayId())
        assertEquals(3, refreshRequests)
        assertEquals(60f, session.physicalDisplayHz, 1e-4f)
        assertEquals(60f, session.effectiveTargetFps, 1e-4f)
    }

    @Test
    fun resumeBeforeAttachmentPreservesValidIdAndLaterAttachmentUpdatesMigratedDisplay() {
        var viewDisplayId: Int? = null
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
            readViewDisplayId = { viewDisplayId },
            onDisplayChanged = { id -> tracker.updateDisplayId(id) },
        )

        // ON_RESUME fires before View attaches (view.display == null): must preserve ID 0 and open gate.
        sync.onResume { resumed ->
            events.add("gate:$resumed:display=${tracker.currentDisplayId()}")
        }
        assertEquals(0, tracker.currentDisplayId())
        assertEquals(60f, session.physicalDisplayHz, 1e-4f)

        // View subsequently attaches on Display 2: authoritative display ID updates and refreshes Hz.
        viewDisplayId = 2
        sync.onViewAttached()
        assertEquals(2, tracker.currentDisplayId())
        assertEquals(120f, session.physicalDisplayHz, 1e-4f)
        assertEquals(120f, session.effectiveTargetFps, 1e-4f)
        assertEquals(
            listOf("gate:true:display=0", "refresh:120"),
            events,
        )
    }

    @Test
    fun attachmentBeforeResumeUpdatesDisplayIdBeforeOpeningGateWithoutDuplicateRefresh() {
        var viewDisplayId: Int? = 2
        val ratesByDisplay = mapOf(0 to 60f, 2 to 120f)
        val events = mutableListOf<String>()
        var refreshRequests = 0
        lateinit var source: AndroidDisplayRefreshRateSource
        val session = RenderInstrumentationSession()
        session.setFpsCap(120)

        val tracker = ActiveDisplayIdTracker(
            initialDisplayId = 0,
            onDisplayChanged = {
                refreshRequests++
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

        val sync = PreviewSurfaceDisplaySync(
            readViewDisplayId = { viewDisplayId },
            onDisplayChanged = { id -> tracker.updateDisplayId(id) },
        )

        // View attaches on Display 2 before ON_RESUME.
        sync.onViewAttached()
        sync.onResume { resumed ->
            events.add("gate:$resumed:display=${tracker.currentDisplayId()}:hz=${source.currentRefreshRateHz()?.toInt()}")
        }

        assertEquals(2, tracker.currentDisplayId())
        assertEquals(1, refreshRequests)
        assertEquals(120f, session.physicalDisplayHz, 1e-4f)
        assertEquals(
            listOf("refresh:120", "gate:true:display=2:hz=120"),
            events,
        )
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

        // When a display move coincides with a Surface size or format change, surface.onChanged
        // syncs the display ID before forwarding resize. (surface.onChanged is NOT guaranteed to
        // fire when dimensions and format are unchanged across displays.)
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
