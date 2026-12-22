package com.izakfoster.vitro.wallpaper

import com.izakfoster.vitro.core.Clock
import com.izakfoster.vitro.core.VitroPaths
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CrashSentinelTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class FakeClock(
        var nowMs: Long = 10_000L,
    ) : Clock {
        override fun monotonicNanos(): Long = nowMs * 1_000_000L
        override fun currentTimeMillis(): Long = nowMs
    }

    private fun newPaths(): VitroPaths {
        return VitroPaths(
            filesDir = tempFolder.newFolder(),
            cacheDir = tempFolder.newFolder(),
        )
    }

    @Test
    fun writePersistsSentinelAndRestartInstanceDetectsCrash() {
        val paths = newPaths()
        val clock = FakeClock()
        val sentinel = CrashSentinel(paths, clock = clock)

        assertNull(sentinel.read())
        assertNull(sentinel.checkForCrash())

        val written = sentinel.write(packageId = "event-horizon", revision = 7L)
        assertEquals(RenderSentinel(packageId = "event-horizon", revision = 7L), written)
        assertTrue(paths.renderSentinelFile.isFile)

        // Simulate a fresh service instance after a GPU driver crash.
        val restarted = CrashSentinel(paths, clock = clock)
        assertEquals(written, restarted.checkForCrash())
    }

    @Test
    fun onHealthyFrameKeepsSentinelUntilThreeSecondsThenClearsOnce() {
        val paths = newPaths()
        val clock = FakeClock(nowMs = 1_000L)
        val sentinel = CrashSentinel(paths, clock = clock)

        // Unarmed sentinel does nothing.
        assertFalse(sentinel.onHealthyFrame())

        sentinel.write(packageId = "event-horizon", revision = 3L)

        clock.nowMs = 3_999L
        assertFalse(sentinel.onHealthyFrame())
        assertTrue(paths.renderSentinelFile.isFile)

        clock.nowMs = 4_000L
        assertTrue(sentinel.onHealthyFrame())
        assertFalse(paths.renderSentinelFile.exists())
        assertNull(sentinel.checkForCrash())

        // Subsequent frames after clearing return false.
        clock.nowMs = 10_000L
        assertFalse(sentinel.onHealthyFrame())
    }

    @Test
    fun clearRemovesSentinelAndCorruptFileIsIgnored() {
        val paths = newPaths()
        val sentinel = CrashSentinel(paths)

        sentinel.write(packageId = "event-horizon", revision = 1L)
        assertTrue(sentinel.clear())
        assertFalse(sentinel.clear())
        assertNull(sentinel.checkForCrash())

        paths.stateDir.mkdirs()
        paths.renderSentinelFile.writeText("{corrupt")
        assertNull(sentinel.checkForCrash())
    }
}
