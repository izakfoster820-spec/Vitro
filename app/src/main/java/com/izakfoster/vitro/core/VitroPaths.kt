package com.izakfoster.vitro.core

import java.io.File

/**
 * Pure JVM path layout for Vitro's on-disk storage (§2.6).
 *
 * ```
 * filesDir/
 *   packages/<id>/manifest.json | scene.frag | preview.webp | textures/<name>.png|.webp
 *   packages/.staging/<uuid>/
 *   packages/.trash/<id>-<ts>/
 *   presets/<presetUuid>.json
 *   state/settings.json
 *   state/active.json
 *   state/wallpaper_status.json
 *   state/validating.json
 *   state/crashed_hashes.json
 *   state/render_sentinel.json
 * cacheDir/
 *   import/<uuid>.vtr
 * ```
 */
class VitroPaths(
    val filesDir: File,
    val cacheDir: File,
) {
    val packagesDir: File get() = File(filesDir, "packages")
    val stagingRootDir: File get() = File(packagesDir, ".staging")
    val trashRootDir: File get() = File(packagesDir, ".trash")
    val presetsDir: File get() = File(filesDir, "presets")
    val stateDir: File get() = File(filesDir, "state")
    val importCacheDir: File get() = File(cacheDir, "import")

    val settingsFile: File get() = File(stateDir, "settings.json")
    val activeConfigFile: File get() = File(stateDir, "active.json")
    val wallpaperStatusFile: File get() = File(stateDir, "wallpaper_status.json")
    val validatingSentinelFile: File get() = File(stateDir, "validating.json")
    val crashedHashesFile: File get() = File(stateDir, "crashed_hashes.json")
    val renderSentinelFile: File get() = File(stateDir, "render_sentinel.json")

    fun packageDir(id: String): File {
        require(PACKAGE_ID_REGEX.matches(id)) { "Invalid package id: $id" }
        return File(packagesDir, id)
    }

    fun packageManifestFile(id: String): File = File(packageDir(id), "manifest.json")

    fun packageFragFile(id: String): File = File(packageDir(id), "scene.frag")

    fun packagePreviewFile(id: String): File = File(packageDir(id), "preview.webp")

    fun stagingDir(uuid: String): File {
        require(SAFE_SEGMENT_REGEX.matches(uuid)) { "Invalid staging id: $uuid" }
        return File(stagingRootDir, uuid)
    }

    fun trashDir(id: String, timestampMs: Long): File {
        require(PACKAGE_ID_REGEX.matches(id)) { "Invalid package id: $id" }
        return File(trashRootDir, "$id-$timestampMs")
    }

    fun presetFile(presetId: String): File {
        require(PRESET_ID_REGEX.matches(presetId)) { "Invalid preset id: $presetId" }
        return File(presetsDir, "$presetId.json")
    }

    fun importCacheFile(uuid: String): File {
        require(SAFE_SEGMENT_REGEX.matches(uuid)) { "Invalid import cache id: $uuid" }
        return File(importCacheDir, "$uuid.vtr")
    }

    companion object {
        val PACKAGE_ID_REGEX: Regex = Regex("^[a-z0-9][a-z0-9._-]{2,63}$")
        val PRESET_ID_REGEX: Regex = Regex("^[A-Za-z0-9][A-Za-z0-9_-]{0,127}$")
        private val SAFE_SEGMENT_REGEX: Regex = Regex("^[A-Za-z0-9._-]{1,128}$")
    }
}
