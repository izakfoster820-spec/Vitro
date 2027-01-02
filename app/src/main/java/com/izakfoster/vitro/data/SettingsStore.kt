package com.izakfoster.vitro.data

import android.content.Context
import com.izakfoster.vitro.core.AtomicFile
import com.izakfoster.vitro.core.VitroActions
import com.izakfoster.vitro.core.VitroJson
import com.izakfoster.vitro.core.VitroPaths
import com.izakfoster.vitro.gl.PathPreference
import com.izakfoster.vitro.gl.TierProfile
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import java.io.IOException

/**
 * User preferences persisted atomically in `filesDir/state/settings.json` (§5.2).
 */
@Serializable
data class VitroSettings(
    val revision: Long = 0L,
    val tier: TierProfile = TierProfile.BALANCED,
    val autoBattery: Boolean = true,
    val gyroSensitivity: Float = 1.0f,
    val launcherScroll: Boolean = true,
    val autoAdaptive: Boolean = false,
    val preferredPath: PathPreference = PathPreference.AUTO,
) {
    companion object {
        val DEFAULT: VitroSettings = VitroSettings()
    }
}

/**
 * Cross-process atomic store for [VitroSettings] with monotonic revision bumping.
 */
class SettingsStore(
    private val paths: VitroPaths,
    private val onReloadBroadcast: ((revision: Long) -> Unit)? = null,
) {
    private val lock = Any()
    private var lastWrittenRevision: Long = 0L

    fun readOrNull(): VitroSettings? {
        val file = paths.settingsFile
        if (!file.isFile) return null
        return try {
            val decoded = VitroJson.strict.decodeFromString<VitroSettings>(file.readText(Charsets.UTF_8))
            decoded.copy(gyroSensitivity = sanitizeSensitivity(decoded.gyroSensitivity))
        } catch (_: IOException) {
            null
        } catch (_: SerializationException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    fun read(): VitroSettings = readOrNull() ?: VitroSettings.DEFAULT

    fun write(settings: VitroSettings, notify: Boolean = true): VitroSettings {
        val updated = synchronized(lock) {
            writeLocked(settings)
        }
        if (notify) {
            onReloadBroadcast?.invoke(updated.revision)
        }
        return updated
    }

    fun update(notify: Boolean = true, transform: (VitroSettings) -> VitroSettings): VitroSettings {
        val updated = synchronized(lock) {
            val current = readOrNull() ?: VitroSettings.DEFAULT
            writeLocked(transform(current))
        }
        if (notify) {
            onReloadBroadcast?.invoke(updated.revision)
        }
        return updated
    }

    private fun writeLocked(settings: VitroSettings): VitroSettings {
        val currentDiskRev = readOrNull()?.revision ?: 0L
        val nextRev = maxOf(currentDiskRev, lastWrittenRevision, settings.revision).coerceAtLeast(0L) + 1L
        val updated = settings.copy(
            revision = nextRev,
            gyroSensitivity = sanitizeSensitivity(settings.gyroSensitivity),
        )
        AtomicFile.writeText(paths.settingsFile, VitroJson.strict.encodeToString(updated))
        lastWrittenRevision = nextRev
        return updated
    }

    private fun sanitizeSensitivity(value: Float): Float {
        return if (value.isFinite()) value.coerceAtLeast(0.0f) else 1.0f
    }

    companion object {
        fun withBroadcast(
            context: Context,
            paths: VitroPaths = VitroPaths(context.filesDir, context.cacheDir),
        ): SettingsStore {
            val appContext = context.applicationContext ?: context
            return SettingsStore(paths = paths) { revision ->
                VitroActions.sendReloadConfig(appContext, VitroActions.SCOPE_SETTINGS, revision)
            }
        }
    }
}
