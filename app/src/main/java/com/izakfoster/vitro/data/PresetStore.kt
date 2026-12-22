package com.izakfoster.vitro.data

import com.izakfoster.vitro.core.AtomicFile
import com.izakfoster.vitro.core.Clock
import com.izakfoster.vitro.core.SystemClock
import com.izakfoster.vitro.core.VitroJson
import com.izakfoster.vitro.core.VitroPaths
import com.izakfoster.vitro.pkg.model.PostOverrides
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonElement
import java.io.File
import java.io.IOException
import java.util.UUID

/**
 * Schema-1 user preset persisted atomically at `filesDir/presets/<presetUuid>.json` (§2.7).
 *
 * Enum overrides in [uniformOverrides] are stored by label, matching [ValueResolver].
 */
@Serializable
data class UserPreset(
    val schema: Int = SCHEMA_VERSION,
    val id: String,
    val name: String,
    val packageId: String,
    val createdAt: Long,
    val uniformOverrides: Map<String, JsonElement> = emptyMap(),
    val post: PostOverrides = PostOverrides(),
) {
    companion object {
        const val SCHEMA_VERSION: Int = 1
    }
}

/**
 * Atomic file-backed CRUD store for [UserPreset] records under `filesDir/presets/`.
 */
class PresetStore(
    private val paths: VitroPaths,
    private val clock: Clock = SystemClock,
    private val idGenerator: () -> String = { UUID.randomUUID().toString() },
) {
    private val lock = Any()

    fun create(
        name: String,
        packageId: String,
        uniformOverrides: Map<String, JsonElement> = emptyMap(),
        post: PostOverrides = PostOverrides(),
    ): UserPreset {
        require(name.isNotBlank()) { "Preset name must not be blank" }
        require(packageId.isNotBlank()) { "Package id must not be blank" }
        val preset = UserPreset(
            schema = UserPreset.SCHEMA_VERSION,
            id = idGenerator(),
            name = name,
            packageId = packageId,
            createdAt = clock.currentTimeMillis(),
            uniformOverrides = uniformOverrides,
            post = post,
        )
        return save(preset)
    }

    fun save(preset: UserPreset): UserPreset = synchronized(lock) {
        saveLocked(preset)
    }

    fun get(id: String): UserPreset? {
        val file = safePresetFile(id) ?: return null
        return readFile(file, expectedId = id)
    }

    fun listAll(): List<UserPreset> {
        val dir = paths.presetsDir
        if (!dir.isDirectory) return emptyList()
        val entries = dir.listFiles() ?: return emptyList()
        val presets = ArrayList<UserPreset>(entries.size)
        for (file in entries) {
            if (!file.isFile || !file.name.endsWith(".json")) continue
            val expectedId = file.name.removeSuffix(".json")
            if (!VitroPaths.PRESET_ID_REGEX.matches(expectedId)) continue
            val preset = readFile(file, expectedId = expectedId) ?: continue
            presets.add(preset)
        }
        presets.sortWith(compareByDescending<UserPreset> { it.createdAt }.thenBy { it.id })
        return presets
    }

    fun listForPackage(packageId: String): List<UserPreset> {
        return listAll().filter { it.packageId == packageId }
    }

    fun rename(id: String, newName: String): UserPreset? = synchronized(lock) {
        require(newName.isNotBlank()) { "Preset name must not be blank" }
        val existing = get(id) ?: return@synchronized null
        saveLocked(existing.copy(name = newName))
    }

    fun delete(id: String): Boolean = synchronized(lock) {
        val file = safePresetFile(id) ?: return@synchronized false
        if (!file.exists()) return@synchronized false
        file.delete()
    }

    private fun saveLocked(preset: UserPreset): UserPreset {
        require(preset.schema == UserPreset.SCHEMA_VERSION) {
            "Unsupported preset schema: ${preset.schema}"
        }
        require(preset.name.isNotBlank()) { "Preset name must not be blank" }
        require(preset.packageId.isNotBlank()) { "Package id must not be blank" }
        val target = paths.presetFile(preset.id)
        val sanitized = preset.copy(post = preset.post.sanitizedFinite())
        AtomicFile.writeText(target, VitroJson.strict.encodeToString(sanitized))
        return sanitized
    }

    private fun safePresetFile(id: String): File? = try {
        paths.presetFile(id)
    } catch (_: IllegalArgumentException) {
        null
    }

    private fun readFile(file: File, expectedId: String): UserPreset? {
        if (!file.isFile) return null
        return try {
            val decoded = VitroJson.strict.decodeFromString<UserPreset>(file.readText(Charsets.UTF_8))
            if (decoded.schema != UserPreset.SCHEMA_VERSION) return null
            if (decoded.id != expectedId) return null
            decoded
        } catch (_: IOException) {
            null
        } catch (_: SerializationException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }
}
