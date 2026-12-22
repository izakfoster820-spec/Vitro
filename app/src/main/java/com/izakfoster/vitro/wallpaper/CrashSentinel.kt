package com.izakfoster.vitro.wallpaper

import com.izakfoster.vitro.core.AtomicFile
import com.izakfoster.vitro.core.Clock
import com.izakfoster.vitro.core.SystemClock
import com.izakfoster.vitro.core.VitroJson
import com.izakfoster.vitro.core.VitroPaths
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import java.io.IOException

/**
 * Render crash sentinel written to `filesDir/state/render_sentinel.json` before a newly loaded
 * package renders its first frame (§3.8).
 */
@Serializable
data class RenderSentinel(
    val packageId: String,
    val revision: Long,
)

/**
 * Manages write, crash-on-restart detection, and post-healthy-frame clearing of
 * `filesDir/state/render_sentinel.json`.
 */
class CrashSentinel(
    private val paths: VitroPaths,
    private val clock: Clock = SystemClock,
    private val healthyDurationMs: Long = DEFAULT_HEALTHY_DURATION_MS,
) {
    private val lock = Any()
    private var armedAtNanos: Long? = null

    init {
        require(healthyDurationMs >= 0L) {
            "healthyDurationMs must be non-negative: $healthyDurationMs"
        }
    }

    fun write(packageId: String, revision: Long): RenderSentinel = synchronized(lock) {
        require(packageId.isNotBlank()) { "packageId must not be blank" }
        val sentinel = RenderSentinel(packageId = packageId, revision = revision)
        AtomicFile.writeText(paths.renderSentinelFile, VitroJson.strict.encodeToString(sentinel))
        armedAtNanos = clock.monotonicNanos()
        sentinel
    }

    fun read(): RenderSentinel? = synchronized(lock) {
        val file = paths.renderSentinelFile
        if (!file.isFile) return@synchronized null
        try {
            VitroJson.strict.decodeFromString<RenderSentinel>(file.readText(Charsets.UTF_8))
        } catch (_: IOException) {
            null
        } catch (_: SerializationException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    fun checkForCrash(): RenderSentinel? = read()

    /**
     * Clears the sentinel once [healthyDurationMs] has elapsed since [write].
     *
     * @return `true` if this call cleared the sentinel, `false` otherwise.
     */
    fun onHealthyFrame(): Boolean = synchronized(lock) {
        val startNanos = armedAtNanos ?: return@synchronized false
        val elapsedNanos = clock.monotonicNanos() - startNanos
        if (elapsedNanos >= healthyDurationMs * NANOS_PER_MS) {
            clearLocked()
            true
        } else {
            false
        }
    }

    fun clear(): Boolean = synchronized(lock) {
        clearLocked()
    }

    private fun clearLocked(): Boolean {
        armedAtNanos = null
        val file = paths.renderSentinelFile
        return file.exists() && file.delete()
    }

    companion object {
        const val DEFAULT_HEALTHY_DURATION_MS: Long = 3_000L
        private const val NANOS_PER_MS: Long = 1_000_000L
    }
}
