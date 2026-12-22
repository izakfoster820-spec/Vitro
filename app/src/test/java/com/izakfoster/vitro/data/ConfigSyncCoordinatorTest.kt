package com.izakfoster.vitro.data

import com.izakfoster.vitro.core.Clock
import com.izakfoster.vitro.core.VitroPaths
import com.izakfoster.vitro.gl.TierProfile
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ConfigSyncCoordinatorTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class FakeClock(
        var nowMs: Long = 0L,
    ) : Clock {
        override fun monotonicNanos(): Long = nowMs * 1_000_000L
        override fun currentTimeMillis(): Long = 1_766_357_100_000L + nowMs
    }

    private class FakeScheduler(
        private val clock: FakeClock,
    ) : ConfigSyncScheduler {
        private var scheduledAtMs: Long? = null
        private var pendingTask: Runnable? = null

        override fun schedule(delayMs: Long, task: Runnable) {
            scheduledAtMs = clock.nowMs + delayMs
            pendingTask = task
        }

        override fun cancel() {
            scheduledAtMs = null
            pendingTask = null
        }

        fun hasPending(): Boolean = pendingTask != null

        fun advanceTo(targetMs: Long) {
            clock.nowMs = targetMs
            while (true) {
                val due = scheduledAtMs ?: return
                val task = pendingTask ?: return
                if (clock.nowMs < due) return
                scheduledAtMs = null
                pendingTask = null
                task.run()
            }
        }
    }

    private class Harness(
        paths: VitroPaths,
        initialActiveRevision: Long = 0L,
        initialSettingsRevision: Long = 0L,
    ) {
        val clock = FakeClock()
        val scheduler = FakeScheduler(clock)
        val activeStore = ActiveConfigStore(paths)
        val settingsStore = SettingsStore(paths)
        val events = mutableListOf<ConfigReloadEvent>()

        val coordinator = ConfigSyncCoordinator(
            paths = paths,
            activeConfigStore = activeStore,
            settingsStore = settingsStore,
            scheduler = scheduler,
            clock = clock,
            debounceMs = ConfigSyncCoordinator.DEFAULT_DEBOUNCE_MS,
            initialActiveRevision = initialActiveRevision,
            initialSettingsRevision = initialSettingsRevision,
            onReload = { events.add(it) },
        )
    }

    private fun newPaths(): VitroPaths {
        return VitroPaths(
            filesDir = tempFolder.newFolder(),
            cacheDir = tempFolder.newFolder(),
        )
    }

    @Test
    fun ignoresStaleRevisionSignalsWithoutScheduling() {
        val h = Harness(newPaths(), initialActiveRevision = 5L, initialSettingsRevision = 3L)

        h.coordinator.onSignal(ConfigScope.ACTIVE, hintedRevision = 5L)
        h.coordinator.onSignal(ConfigScope.ACTIVE, hintedRevision = 2L)
        h.coordinator.onSignal(ConfigScope.SETTINGS, hintedRevision = 3L)
        h.coordinator.onSignal(ConfigScope.SETTINGS, hintedRevision = 1L)

        assertFalse(h.scheduler.hasPending())
        h.scheduler.advanceTo(200L)
        assertTrue(h.events.isEmpty())
    }

    @Test
    fun deduplicatesBroadcastAndMovedToWithinAndAcrossDebounceWindows() {
        val h = Harness(newPaths())

        // Write rev 1 and simulate both broadcast (rev=1) and FileObserver MOVED_TO (null).
        h.activeStore.write(ActiveConfig(packageId = "event-horizon"), notify = false)
        h.coordinator.onSignal(ConfigScope.ACTIVE, hintedRevision = 1L)
        h.clock.nowMs = 10L
        h.coordinator.onSignal(ConfigScope.ACTIVE, hintedRevision = null)

        h.scheduler.advanceTo(59L)
        assertTrue(h.events.isEmpty())

        h.scheduler.advanceTo(60L)
        assertEquals(1, h.events.size)
        assertTrue(h.events[0].activeChanged)
        assertFalse(h.events[0].settingsChanged)
        assertEquals(1L, h.events[0].active?.revision)

        // Delayed duplicate MOVED_TO after flush still produces no second reload.
        h.clock.nowMs = 100L
        h.coordinator.onSignal(ConfigScope.ACTIVE, hintedRevision = null)
        h.scheduler.advanceTo(150L)
        assertEquals(1, h.events.size)
    }

    @Test
    fun coalescesRapidSignalsWithTrailing50msDebounce() {
        val h = Harness(newPaths())

        h.activeStore.write(ActiveConfig(packageId = "pkg-1"), notify = false)
        h.coordinator.onSignal(ConfigScope.ACTIVE, hintedRevision = 1L)

        h.clock.nowMs = 20L
        h.activeStore.write(ActiveConfig(packageId = "pkg-2"), notify = false)
        h.coordinator.onSignal(ConfigScope.ACTIVE, hintedRevision = 2L)

        h.clock.nowMs = 40L
        h.activeStore.write(ActiveConfig(packageId = "pkg-3"), notify = false)
        h.coordinator.onSignal(ConfigScope.ACTIVE, hintedRevision = 3L)

        h.scheduler.advanceTo(50L)
        assertTrue(h.events.isEmpty())
        h.scheduler.advanceTo(89L)
        assertTrue(h.events.isEmpty())

        h.scheduler.advanceTo(90L)
        assertEquals(1, h.events.size)
        assertEquals(3L, h.events[0].active?.revision)
        assertEquals("pkg-3", h.events[0].active?.packageId)
    }

    @Test
    fun tracksActiveAndSettingsRevisionsIndependentlyAndCombinesCoalescedEvent() {
        val h = Harness(newPaths(), initialActiveRevision = 41L, initialSettingsRevision = 0L)

        // Active rev 42 and settings rev 1 (smaller number than active rev 42!) must both apply.
        h.activeStore.write(ActiveConfig(revision = 41L, packageId = "event-horizon"), notify = false)
        h.settingsStore.write(VitroSettings(tier = TierProfile.ULTRA), notify = false)

        h.coordinator.onSignal(ConfigScope.ACTIVE, hintedRevision = 42L)
        h.clock.nowMs = 15L
        h.coordinator.onSignal(ConfigScope.SETTINGS, hintedRevision = 1L)

        h.scheduler.advanceTo(65L)
        assertEquals(1, h.events.size)
        val event = h.events[0]
        assertTrue(event.activeChanged)
        assertTrue(event.settingsChanged)
        assertEquals(42L, event.active?.revision)
        assertEquals(1L, event.settings.revision)
        assertEquals(TierProfile.ULTRA, event.settings.tier)
    }

    @Test
    fun checkGateOpenPicksUpMissedBroadcastDetectsSameLengthAtomicReplaceAndPreventsDuplicate() {
        val h = Harness(newPaths())

        assertFalse(h.coordinator.checkGateOpen())

        // Write active.json with NO broadcast signal at all.
        h.activeStore.write(
            ActiveConfig(packageId = "pkg-a", values = mapOf("k" to JsonPrimitive(1))),
            notify = false,
        )
        assertTrue(h.coordinator.checkGateOpen())
        assertEquals(1, h.events.size)
        assertEquals("pkg-a", h.events[0].active?.packageId)

        // Unchanged file returns false.
        assertFalse(h.coordinator.checkGateOpen())
        assertEquals(1, h.events.size)

        // Same-timestamp, same-length atomic replacement (different inode fileKey) is detected.
        h.activeStore.write(
            ActiveConfig(packageId = "pkg-b", values = mapOf("k" to JsonPrimitive(2))),
            notify = false,
        )
        // Also simulate a broadcast arriving just before gate-open; gate-open applies immediately
        // and the later debounce flush must NOT emit a duplicate event.
        h.coordinator.onSignal(ConfigScope.ACTIVE, hintedRevision = 2L)
        assertTrue(h.coordinator.checkGateOpen())
        assertEquals(2, h.events.size)
        assertEquals("pkg-b", h.events[1].active?.packageId)

        h.scheduler.advanceTo(100L)
        assertEquals(2, h.events.size)
    }

    @Test
    fun closeCancelsPendingDebounceAndIgnoresSubsequentSignalsAndGateOpens() {
        val h = Harness(newPaths())

        h.activeStore.write(ActiveConfig(packageId = "event-horizon"), notify = false)
        h.coordinator.onSignal(ConfigScope.ACTIVE, hintedRevision = 1L)
        assertTrue(h.scheduler.hasPending())

        h.coordinator.close()
        assertFalse(h.scheduler.hasPending())

        h.scheduler.advanceTo(200L)
        h.coordinator.onSignal(ConfigScope.ACTIVE, hintedRevision = 2L)
        assertFalse(h.coordinator.checkGateOpen())
        assertTrue(h.events.isEmpty())
    }

    @Test
    fun clearActiveConfigBumpsRevisionAndDeliversNullPackageId() {
        val h = Harness(newPaths())

        h.activeStore.write(ActiveConfig(packageId = "event-horizon"), notify = false)
        assertTrue(h.coordinator.checkGateOpen())
        assertEquals("event-horizon", h.events.last().active?.packageId)

        h.activeStore.clear(notify = false)
        h.coordinator.onSignal(ConfigScope.ACTIVE, hintedRevision = 2L)
        h.scheduler.advanceTo(50L)

        assertEquals(2, h.events.size)
        assertTrue(h.events[1].activeChanged)
        assertEquals(2L, h.events[1].active?.revision)
        assertNull(h.events[1].active?.packageId)
    }
}
