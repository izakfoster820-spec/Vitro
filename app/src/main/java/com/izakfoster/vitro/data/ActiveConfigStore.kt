package com.izakfoster.vitro.data

import android.content.Context
import com.izakfoster.vitro.core.AtomicFile
import com.izakfoster.vitro.core.VitroActions
import com.izakfoster.vitro.core.VitroJson
import com.izakfoster.vitro.core.VitroPaths
import com.izakfoster.vitro.pkg.model.PostOverrides
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonElement
import java.io.IOException

/**
 * Active wallpaper configuration persisted atomically in `filesDir/state/active.json` (§5.2).
 *
 * Resolved parameter values are stored inline (enums by label) so editing or deleting
 * [sourcePresetId] never mutates or breaks the running wallpaper.
 */
@Serializable
data class ActiveConfig(
    val revision: Long = 0L,
    val packageId: String? = null,
    val sourcePresetId: String? = null,
    val values: Map<String, JsonElement> = emptyMap(),
    val post: PostOverrides = PostOverrides(),
)

/**
 * Replaces non-finite floats with `null` so strict JSON encoding never fails.
 */
internal fun PostOverrides.sanitizedFinite(): PostOverrides = copy(
    exposure = exposure?.takeIf { it.isFinite() },
    bloomIntensity = bloomIntensity?.takeIf { it.isFinite() },
    bloomThreshold = bloomThreshold?.takeIf { it.isFinite() },
)

/**
 * Cross-process atomic store for [ActiveConfig] with monotonic revision bumping.
 */
class ActiveConfigStore(
    private val paths: VitroPaths,
    private val onReloadBroadcast: ((revision: Long) -> Unit)? = null,
) {
    private val lock = Any()
    private var lastWrittenRevision: Long = 0L

    fun read(): ActiveConfig? {
        val file = paths.activeConfigFile
        if (!file.isFile) return null
        return try {
            VitroJson.strict.decodeFromString<ActiveConfig>(file.readText(Charsets.UTF_8))
        } catch (_: IOException) {
            null
        } catch (_: SerializationException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    fun write(config: ActiveConfig, notify: Boolean = true): ActiveConfig {
        val updated = synchronized(lock) {
            val currentDiskRev = read()?.revision ?: 0L
            val nextRev = maxOf(currentDiskRev, lastWrittenRevision, config.revision).coerceAtLeast(0L) + 1L
            val sanitized = config.copy(
                revision = nextRev,
                post = config.post.sanitizedFinite(),
            )
            AtomicFile.writeText(paths.activeConfigFile, VitroJson.strict.encodeToString(sanitized))
            lastWrittenRevision = nextRev
            sanitized
        }
        if (notify) {
            onReloadBroadcast?.invoke(updated.revision)
        }
        return updated
    }

    fun clear(notify: Boolean = true): ActiveConfig {
        return write(
            config = ActiveConfig(
                packageId = null,
                sourcePresetId = null,
                values = emptyMap(),
                post = PostOverrides(),
            ),
            notify = notify,
        )
    }

    companion object {
        fun withBroadcast(
            context: Context,
            paths: VitroPaths = VitroPaths(context.filesDir, context.cacheDir),
        ): ActiveConfigStore {
            val appContext = context.applicationContext ?: context
            return ActiveConfigStore(paths = paths) { revision ->
                VitroActions.sendReloadConfig(appContext, VitroActions.SCOPE_ACTIVE, revision)
            }
        }
    }
}
