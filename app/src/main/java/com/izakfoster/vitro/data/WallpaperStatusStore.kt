package com.izakfoster.vitro.data

import android.content.Context
import com.izakfoster.vitro.core.AtomicFile
import com.izakfoster.vitro.core.Clock
import com.izakfoster.vitro.core.SystemClock
import com.izakfoster.vitro.core.VitroActions
import com.izakfoster.vitro.core.VitroJson
import com.izakfoster.vitro.core.VitroPaths
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import java.io.IOException

@Serializable
enum class WallpaperState {
    OK,
    SAFE_MODE,
    ERROR,
    FAILED,
}

/**
 * Reverse-channel wallpaper runtime status written atomically by `:wallpaper` to
 * `filesDir/state/wallpaper_status.json` (§5.4).
 */
@Serializable
data class WallpaperStatus(
    val appliedRevision: Long = 0L,
    val state: WallpaperState = WallpaperState.SAFE_MODE,
    val reason: String? = null,
    val packageId: String? = null,
    val message: String? = null,
    val hdrFormat: String? = null,
    val glRenderer: String? = null,
    val updatedAt: Long = 0L,
) {
    companion object {
        const val REASON_CRASHED_ON_LOAD: String = "CRASHED_ON_LOAD"
        const val REASON_TOO_HEAVY: String = "TOO_HEAVY"
        const val REASON_NO_PACKAGE: String = "NO_PACKAGE"
        const val REASON_PACKAGE_MISSING: String = "PACKAGE_MISSING"
    }
}

/**
 * Cross-process atomic store for [WallpaperStatus] with optional `ACTION_STATUS_UPDATED` broadcast.
 */
class WallpaperStatusStore(
    private val paths: VitroPaths,
    private val clock: Clock = SystemClock,
    private val onStatusBroadcast: ((revision: Long) -> Unit)? = null,
) {
    private val lock = Any()

    fun read(): WallpaperStatus? {
        val file = paths.wallpaperStatusFile
        if (!file.isFile) return null
        return try {
            VitroJson.strict.decodeFromString<WallpaperStatus>(file.readText(Charsets.UTF_8))
        } catch (_: IOException) {
            null
        } catch (_: SerializationException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    fun write(status: WallpaperStatus, notify: Boolean = true): WallpaperStatus {
        val written = synchronized(lock) {
            val timestamped = if (status.updatedAt <= 0L) {
                status.copy(updatedAt = clock.currentTimeMillis())
            } else {
                status
            }
            AtomicFile.writeText(paths.wallpaperStatusFile, VitroJson.strict.encodeToString(timestamped))
            timestamped
        }
        if (notify) {
            onStatusBroadcast?.invoke(written.appliedRevision)
        }
        return written
    }

    companion object {
        fun withBroadcast(
            context: Context,
            paths: VitroPaths = VitroPaths(context.filesDir, context.cacheDir),
            clock: Clock = SystemClock,
        ): WallpaperStatusStore {
            val appContext = context.applicationContext ?: context
            return WallpaperStatusStore(paths = paths, clock = clock) { revision ->
                VitroActions.sendStatusUpdated(appContext, revision)
            }
        }
    }
}
