package com.izakfoster.vitro.pkg

import com.izakfoster.vitro.core.AtomicFile
import com.izakfoster.vitro.core.Clock
import com.izakfoster.vitro.core.SystemClock
import com.izakfoster.vitro.core.VitroJson
import com.izakfoster.vitro.core.VitroPaths
import com.izakfoster.vitro.pkg.model.CrashedHashes
import com.izakfoster.vitro.pkg.model.InstalledPackage
import com.izakfoster.vitro.pkg.model.LoadedPackage
import com.izakfoster.vitro.pkg.model.LoadedTexture
import com.izakfoster.vitro.pkg.model.MultiPathPackage
import com.izakfoster.vitro.pkg.model.ValidatorSentinel
import kotlinx.serialization.encodeToString
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

data class StartupCleanupResult(
    val skipped: Boolean,
    val crashedSentinel: ValidatorSentinel? = null,
    val cleanedStagingEntries: Int = 0,
    val cleanedTrashEntries: Int = 0,
    val cleanedImportCacheEntries: Int = 0,
)

sealed interface InstallOutcome {
    data class Installed(val installedPackage: InstalledPackage) : InstallOutcome
    data class Replaced(val installedPackage: InstalledPackage) : InstallOutcome
    data class AlreadyExists(val existing: InstalledPackage) : InstallOutcome
}

/**
 * Atomic on-disk package store under `filesDir/packages/<id>/` (§2.5, §2.6, Guardrail #5).
 *
 * Pure JVM (zero Android framework or `SharedPreferences` dependencies).
 * [startupCleanup] MUST only execute in the default UI process (`isMainProcess == true`),
 * never in `:wallpaper`, to avoid deleting active staging directories mid-import (A10).
 */
class PackageStore(
    val paths: VitroPaths,
    private val clock: Clock = SystemClock,
) {
    /**
     * Cleans abandoned `.staging`, `.trash`, and `cacheDir/import` entries, and
     * inspects `state/validating.json` for a prior GPU-driver crash sentinel (`E701`).
     *
     * No-ops safely when [isMainProcess] is false (e.g. `:wallpaper` process).
     */
    fun startupCleanup(isMainProcess: Boolean): StartupCleanupResult {
        if (!isMainProcess) {
            return StartupCleanupResult(skipped = true)
        }

        val recoveredSentinel = recoverValidatingSentinel()
        val stagingCleaned = deleteChildren(paths.stagingRootDir)
        val trashCleaned = deleteChildren(paths.trashRootDir)
        val cacheCleaned = deleteChildren(paths.importCacheDir)

        return StartupCleanupResult(
            skipped = false,
            crashedSentinel = recoveredSentinel,
            cleanedStagingEntries = stagingCleaned,
            cleanedTrashEntries = trashCleaned,
            cleanedImportCacheEntries = cacheCleaned,
        )
    }

    fun isCrashQuarantined(sha256: String): Boolean {
        val normalized = sha256.lowercase()
        if (normalized in crashedHashes()) return true
        // Also inspect an uncleaned validating.json defensively in case startupCleanup wasn't run yet.
        val activeSentinel = readValidatingSentinelOrNull()
        return activeSentinel?.sha256?.lowercase() == normalized
    }

    fun crashedHashes(): Set<String> {
        val file = paths.crashedHashesFile
        if (!file.isFile) return emptySet()
        return try {
            VitroJson.strict.decodeFromString<CrashedHashes>(file.readText(Charsets.UTF_8))
                .hashes
                .mapTo(HashSet()) { it.lowercase() }
        } catch (_: Exception) {
            emptySet()
        }
    }

    fun listInstalled(): List<InstalledPackage> {
        val root = paths.packagesDir
        if (!root.isDirectory) return emptyList()
        val children = root.listFiles() ?: return emptyList()
        val result = ArrayList<InstalledPackage>()
        for (dir in children) {
            if (!dir.isDirectory || dir.name.startsWith(".")) continue
            if (!VitroPaths.PACKAGE_ID_REGEX.matches(dir.name)) continue
            readInstalledFromDir(dir)?.let { result.add(it) }
        }
        return result.sortedWith(compareBy<InstalledPackage> { it.manifest.name.lowercase() }.thenBy { it.id })
    }

    fun getInstalled(id: String): InstalledPackage? {
        if (!VitroPaths.PACKAGE_ID_REGEX.matches(id)) return null
        val dir = paths.packageDir(id)
        if (!dir.isDirectory) return null
        return readInstalledFromDir(dir)
    }

    /**
     * Loads an installed package into Strike 1's [LoadedPackage] representation.
     */
    fun loadPackage(id: String): LoadedPackage? {
        val installed = getInstalled(id) ?: return null
        if (installed.manifest.schema != ManifestValidator.SCHEMA_V1) return null
        val fragFile = File(installed.directory, "scene.frag")
        if (!fragFile.isFile) return null
        val fragSource = fragFile.readText(Charsets.UTF_8)
        val loadedTextures = installed.manifest.textures.map { spec ->
            val resolvedFile = TextureBoundsValidator.resolveSafeTextureFile(installed.directory, spec.resolvedPath)
                ?: return null
            LoadedTexture(
                spec = spec,
                absolutePath = resolvedFile.absolutePath,
            )
        }
        return LoadedPackage(
            id = installed.id,
            fragSource = fragSource,
            textures = loadedTextures,
            post = installed.manifest.post,
        )
    }

    /**
     * Loads either a schema 1 package (adapted to a single default path) or a minimal
     * schema 2 package (with `HIGH` and `LITE` paths) into [MultiPathPackage].
     */
    fun loadMultiPathPackage(id: String): MultiPathPackage? {
        val installed = getInstalled(id) ?: return null
        return PackagePathAdapter.fromDirectory(installed.manifest, installed.directory)
    }

    /**
     * Atomically installs a validated [stagingDir] into `packages/<id>` (§2.5).
     *
     * On replace (`replaceExisting == true`), moves existing `packages/<id>` -> `.trash/<id>-<ts>`,
     * moves [stagingDir] -> `packages/<id>` (rolling back from trash on failure), then deletes trash.
     */
    fun installFromStaging(
        stagingDir: File,
        id: String,
        replaceExisting: Boolean,
    ): InstallOutcome {
        require(stagingDir.isDirectory) { "Staging directory does not exist: ${stagingDir.path}" }
        paths.packagesDir.mkdirs()
        val targetDir = paths.packageDir(id)

        if (!targetDir.exists()) {
            AtomicFile.moveAtomically(stagingDir, targetDir)
            val installed = checkNotNull(readInstalledFromDir(targetDir)) {
                "Installed package '$id' failed verification readback"
            }
            return InstallOutcome.Installed(installed)
        }

        if (!replaceExisting) {
            val existing = readInstalledFromDir(targetDir)
            if (existing != null) {
                return InstallOutcome.AlreadyExists(existing)
            }
            // Corrupt/partial leftover dir with same id: safely replace via trash swap.
        }

        paths.trashRootDir.mkdirs()
        val trashDir = uniqueTrashDir(id)
        AtomicFile.moveAtomically(targetDir, trashDir)
        try {
            AtomicFile.moveAtomically(stagingDir, targetDir)
        } catch (t: Throwable) {
            // Roll back the previous installed package if the staging rename fails.
            try {
                AtomicFile.moveAtomically(trashDir, targetDir)
            } catch (_: Throwable) {
                // Best-effort rollback; startupCleanup cleans .trash if interrupted.
            }
            throw t
        }
        trashDir.deleteRecursively()

        val installed = checkNotNull(readInstalledFromDir(targetDir)) {
            "Replaced package '$id' failed verification readback"
        }
        return InstallOutcome.Replaced(installed)
    }

    fun deletePackage(id: String): Boolean {
        if (!VitroPaths.PACKAGE_ID_REGEX.matches(id)) return false
        val targetDir = paths.packageDir(id)
        if (!targetDir.exists()) return false

        paths.trashRootDir.mkdirs()
        val trashDir = uniqueTrashDir(id)
        try {
            AtomicFile.moveAtomically(targetDir, trashDir)
        } catch (_: IOException) {
            return targetDir.deleteRecursively()
        }
        trashDir.deleteRecursively()
        return true
    }

    /**
     * Re-zips an installed package into a valid `.vtr` archive written to [output].
     */
    fun exportPackage(id: String, output: OutputStream): Boolean {
        val installed = getInstalled(id) ?: return false
        val root = installed.directory
        val files = collectPackageFiles(root)
        ZipOutputStream(output).use { zos ->
            for (relPath in files) {
                val file = File(root, relPath)
                zos.putNextEntry(ZipEntry(relPath))
                file.inputStream().use { it.copyTo(zos) }
                zos.closeEntry()
            }
        }
        return true
    }

    private fun recoverValidatingSentinel(): ValidatorSentinel? {
        val sentinelFile = paths.validatingSentinelFile
        if (!sentinelFile.exists()) return null
        val sentinel = readValidatingSentinelOrNull()
        if (sentinel != null && sentinel.sha256.isNotBlank()) {
            val updated = crashedHashes() + sentinel.sha256.lowercase()
            AtomicFile.writeText(
                paths.crashedHashesFile,
                VitroJson.strict.encodeToString(CrashedHashes(updated)),
            )
        }
        sentinelFile.delete()
        return sentinel
    }

    private fun readValidatingSentinelOrNull(): ValidatorSentinel? {
        val sentinelFile = paths.validatingSentinelFile
        if (!sentinelFile.isFile) return null
        return try {
            VitroJson.strict.decodeFromString<ValidatorSentinel>(sentinelFile.readText(Charsets.UTF_8))
        } catch (_: Exception) {
            null
        }
    }

    private fun readInstalledFromDir(dir: File): InstalledPackage? {
        val manifestFile = File(dir, "manifest.json")
        if (!manifestFile.isFile) return null
        val validated = ManifestValidator.validate(manifestFile.readBytes())
        if (validated !is ManifestValidationResult.Valid) return null
        val manifest = validated.manifest
        if (manifest.id != dir.name) return null
        when (manifest.schema) {
            ManifestValidator.SCHEMA_V1 -> {
                if (!File(dir, "scene.frag").isFile) return null
            }
            ManifestValidator.SCHEMA_V2 -> {
                val pathsSpec = manifest.paths ?: return null
                if (PackagePathAdapter.resolveSafeShaderFile(dir, pathsSpec.high.shader) == null) return null
                if (PackagePathAdapter.resolveSafeShaderFile(dir, pathsSpec.lite.shader) == null) return null
            }
            else -> return null
        }
        val preview = File(dir, "preview.webp").takeIf { it.isFile }
        return InstalledPackage(
            id = dir.name,
            manifest = manifest,
            directory = dir,
            previewFile = preview,
            sizeBytes = directorySizeBytes(dir),
        )
    }

    private fun uniqueTrashDir(id: String): File {
        val base = paths.trashDir(id, clock.currentTimeMillis())
        if (!base.exists()) return base
        var suffix = 1
        while (true) {
            val candidate = File(paths.trashRootDir, "${base.name}-$suffix")
            if (!candidate.exists()) return candidate
            suffix++
        }
    }

    private fun deleteChildren(dir: File): Int {
        if (!dir.isDirectory) return 0
        var count = 0
        for (child in dir.listFiles().orEmpty()) {
            if (child.deleteRecursively()) {
                count++
            }
        }
        return count
    }

    private fun directorySizeBytes(dir: File): Long {
        var total = 0L
        dir.walkTopDown().forEach { f ->
            if (f.isFile) total += f.length()
        }
        return total
    }

    private fun collectPackageFiles(root: File): List<String> {
        val result = ArrayList<String>()
        for (name in listOf("manifest.json", "scene.frag", "preview.webp")) {
            if (File(root, name).isFile) {
                result.add(name)
            }
        }
        for (dirName in listOf("textures", "assets", "paths")) {
            val subDir = File(root, dirName)
            if (subDir.isDirectory) {
                subDir.listFiles()
                    .orEmpty()
                    .filter { it.isFile }
                    .sortedBy { it.name }
                    .forEach { result.add("$dirName/${it.name}") }
            }
        }
        return result
    }
}
