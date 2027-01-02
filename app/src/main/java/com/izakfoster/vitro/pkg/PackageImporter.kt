package com.izakfoster.vitro.pkg

import com.izakfoster.vitro.core.AtomicFile
import com.izakfoster.vitro.core.VitroJson
import com.izakfoster.vitro.core.VitroPaths
import com.izakfoster.vitro.pkg.model.ImportError
import com.izakfoster.vitro.pkg.model.ImportWarning
import com.izakfoster.vitro.pkg.model.InstalledPackage
import com.izakfoster.vitro.pkg.model.Manifest
import com.izakfoster.vitro.pkg.model.Stage
import com.izakfoster.vitro.pkg.model.ValidatorSentinel
import kotlinx.serialization.encodeToString
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.security.MessageDigest
import java.util.UUID

sealed interface ShaderValidationOutcome {
    data class Valid(
        val warnings: List<ImportWarning>,
        val medianFrameMs: Double,
        val generatedPreview: Boolean,
    ) : ShaderValidationOutcome

    data class Invalid(val error: ImportError) : ShaderValidationOutcome
}

/**
 * Abstraction for the GPU validation stage (implemented by [GlValidator] on Android).
 */
fun interface ShaderValidator {
    fun validate(
        manifest: Manifest,
        fragSource: String,
        stagingDir: File,
    ): ShaderValidationOutcome

    fun validate(
        manifest: Manifest,
        fragSource: String,
        stagingDir: File,
        shaderFileName: String,
    ): ShaderValidationOutcome = validate(manifest, fragSource, stagingDir)
}

/**
 * Handle returned when an incoming validated package collides with an already-installed
 * package id (§2.5, E6). Call [confirmReplace] to perform the atomic trash swap, or
 * [cancel] to discard the staged files.
 */
class PendingReplace internal constructor(
    private val store: PackageStore,
    private val stagingDir: File,
    private val id: String,
    private val warnings: List<ImportWarning>,
) {
    private var completed: Boolean = false

    fun confirmReplace(): ImportResult {
        if (completed) {
            return ImportResult.Failed(
                ImportError(
                    code = "E700",
                    stage = Stage.TRIAL,
                    message = "Replace confirmation was already consumed.",
                ),
            )
        }
        completed = true
        return try {
            when (val outcome = store.installFromStaging(stagingDir, id, replaceExisting = true)) {
                is InstallOutcome.Installed -> ImportResult.Installed(
                    installedPackage = outcome.installedPackage,
                    warnings = warnings,
                    replaced = false,
                )
                is InstallOutcome.Replaced -> ImportResult.Installed(
                    installedPackage = outcome.installedPackage,
                    warnings = warnings,
                    replaced = true,
                )
                is InstallOutcome.AlreadyExists -> ImportResult.Failed(
                    ImportError(
                        code = "E700",
                        stage = Stage.TRIAL,
                        message = "Unexpected package collision during replace.",
                    ),
                )
            }
        } catch (t: Throwable) {
            stagingDir.deleteRecursively()
            ImportResult.Failed(
                ImportError(
                    code = "E700",
                    stage = Stage.TRIAL,
                    message = "Failed to replace installed package '$id': ${t.message ?: "I/O error"}.",
                    rawLog = t.stackTraceToString(),
                ),
            )
        }
    }

    fun cancel() {
        if (!completed) {
            completed = true
            stagingDir.deleteRecursively()
        }
    }
}

sealed interface ImportResult {
    data class Installed(
        val installedPackage: InstalledPackage,
        val warnings: List<ImportWarning>,
        val replaced: Boolean,
    ) : ImportResult

    data class NeedsReplaceConfirmation(
        val existing: InstalledPackage,
        val incoming: Manifest,
        val warnings: List<ImportWarning>,
        val pendingInstall: PendingReplace,
    ) : ImportResult

    data class Failed(val error: ImportError) : ImportResult
}

/**
 * End-to-end atomic `.vtr` import pipeline (§2.5).
 *
 * Pipeline order:
 * 1. Stage copy (64 MB cap `E101`) + SHA-256 digest
 * 2. Crash-quarantine check (`E701` from prior `validating.json` sentinel)
 * 3. [VtrArchiveReader] secure ZIP extract into `packages/.staging/<uuid>/`
 * 4. [ManifestValidator] strict schema 1 / schema 2 validation
 * 5. [ShaderSourceRules] static GLSL rules + multi-out check
 * 6. Write `state/validating.json` sentinel -> run [ShaderValidator] (`GlValidator`) -> clear sentinel
 * 7. Atomic install or return [ImportResult.NeedsReplaceConfirmation]
 *
 * Every failure or unexpected exception deletes staging, temp cache, and sentinel files.
 */
class PackageImporter(
    private val paths: VitroPaths,
    private val store: PackageStore,
    private val shaderValidator: ShaderValidator,
    private val archiveLimits: ArchiveLimits = ArchiveLimits(),
) {

    fun importStream(input: InputStream): ImportResult {
        val uuid = UUID.randomUUID().toString()
        val cachedZip = paths.importCacheFile(uuid)
        cachedZip.parentFile?.mkdirs()

        try {
            val sha256 = copyStreamWithCapAndHash(input, cachedZip, archiveLimits.maxArchiveBytes)
                ?: return ImportResult.Failed(
                    ImportError(
                        code = "E101",
                        stage = Stage.ARCHIVE,
                        message = "Archive exceeds the ${archiveLimits.maxArchiveBytes} byte size limit.",
                    ),
                )
            return importValidatedZip(cachedZip, sha256, uuid)
        } catch (t: Throwable) {
            return ImportResult.Failed(
                ImportError(
                    code = "E100",
                    stage = Stage.ARCHIVE,
                    message = "Failed to read archive stream: ${t.message ?: "I/O error"}.",
                    rawLog = t.stackTraceToString(),
                ),
            )
        } finally {
            cachedZip.delete()
        }
    }

    fun importArchive(archiveFile: File): ImportResult {
        if (!archiveFile.isFile) {
            return ImportResult.Failed(
                ImportError(
                    code = "E100",
                    stage = Stage.ARCHIVE,
                    message = "Archive file does not exist or cannot be read.",
                ),
            )
        }
        if (archiveFile.length() > archiveLimits.maxArchiveBytes) {
            return ImportResult.Failed(
                ImportError(
                    code = "E101",
                    stage = Stage.ARCHIVE,
                    message = "Archive size (${archiveFile.length()} bytes) exceeds the ${archiveLimits.maxArchiveBytes} byte limit.",
                ),
            )
        }
        val sha256 = try {
            sha256Hex(archiveFile)
        } catch (t: Throwable) {
            return ImportResult.Failed(
                ImportError(
                    code = "E100",
                    stage = Stage.ARCHIVE,
                    message = "Unable to hash archive: ${t.message ?: "I/O error"}.",
                    rawLog = t.stackTraceToString(),
                ),
            )
        }
        return importValidatedZip(archiveFile, sha256, UUID.randomUUID().toString())
    }

    private fun importValidatedZip(archiveFile: File, sha256: String, uuid: String): ImportResult {
        if (store.isCrashQuarantined(sha256)) {
            return ImportResult.Failed(
                ImportError(
                    code = "E701",
                    stage = Stage.TRIAL,
                    message = "Crashed the GPU driver on this device.",
                ),
            )
        }

        val stagingDir = paths.stagingDir(uuid)
        var keepStaging = false
        try {
            // Stage 1: Secure ZIP extraction
            val extracted = when (val res = VtrArchiveReader.extract(archiveFile, stagingDir, archiveLimits)) {
                is ArchiveExtractResult.Success -> res
                is ArchiveExtractResult.Error -> return ImportResult.Failed(res.error)
            }

            // Stage 2: Strict manifest validation
            val manifestBytes = File(stagingDir, "manifest.json").readBytes()
            val manifest = when (
                val res = ManifestValidator.validate(manifestBytes, availableFiles = extracted.extractedFiles)
            ) {
                is ManifestValidationResult.Valid -> res.manifest
                is ManifestValidationResult.Invalid -> return ImportResult.Failed(res.error)
            }

            // Stage 3 & Stage 4: Static GLSL source rules + GPU validation wrapped in crash sentinel
            val warnings = when (manifest.schema) {
                ManifestValidator.SCHEMA_V1 -> {
                    val fragBytes = File(stagingDir, "scene.frag").readBytes()
                    val fragSource = when (val res = ShaderSourceRules.validate(fragBytes, fileName = "scene.frag")) {
                        is SourceValidationResult.Valid -> res.source
                        is SourceValidationResult.Invalid -> return ImportResult.Failed(res.error)
                    }

                    AtomicFile.writeText(
                        paths.validatingSentinelFile,
                        VitroJson.strict.encodeToString(ValidatorSentinel(id = manifest.id, sha256 = sha256)),
                    )
                    val glOutcome = try {
                        shaderValidator.validate(manifest, fragSource, stagingDir, "scene.frag")
                    } finally {
                        paths.validatingSentinelFile.delete()
                    }

                    when (glOutcome) {
                        is ShaderValidationOutcome.Valid -> glOutcome.warnings
                        is ShaderValidationOutcome.Invalid -> return ImportResult.Failed(glOutcome.error)
                    }
                }

                ManifestValidator.SCHEMA_V2 -> {
                    val pathsSpec = manifest.paths ?: return ImportResult.Failed(
                        ImportError(
                            code = "E210",
                            stage = Stage.MANIFEST,
                            message = "paths: required object is missing for schema 2 manifest.",
                            file = "manifest.json",
                            jsonPath = "paths",
                        ),
                    )
                    val highFile = PackagePathAdapter.resolveSafeShaderFile(stagingDir, pathsSpec.high.shader)
                        ?: return ImportResult.Failed(
                            ImportError(
                                code = "E210",
                                stage = Stage.MANIFEST,
                                message = "paths.high.shader: missing or invalid shader file '${pathsSpec.high.shader}'.",
                                file = pathsSpec.high.shader,
                                jsonPath = "paths.high.shader",
                            ),
                        )
                    val liteFile = PackagePathAdapter.resolveSafeShaderFile(stagingDir, pathsSpec.lite.shader)
                        ?: return ImportResult.Failed(
                            ImportError(
                                code = "E210",
                                stage = Stage.MANIFEST,
                                message = "paths.lite.shader: missing or invalid shader file '${pathsSpec.lite.shader}'.",
                                file = pathsSpec.lite.shader,
                                jsonPath = "paths.lite.shader",
                            ),
                        )

                    val highSource = when (
                        val res = ShaderSourceRules.validate(highFile.readBytes(), fileName = pathsSpec.high.shader)
                    ) {
                        is SourceValidationResult.Valid -> res.source
                        is SourceValidationResult.Invalid -> return ImportResult.Failed(res.error)
                    }
                    val liteSource = when (
                        val res = ShaderSourceRules.validate(liteFile.readBytes(), fileName = pathsSpec.lite.shader)
                    ) {
                        is SourceValidationResult.Valid -> res.source
                        is SourceValidationResult.Invalid -> return ImportResult.Failed(res.error)
                    }

                    AtomicFile.writeText(
                        paths.validatingSentinelFile,
                        VitroJson.strict.encodeToString(ValidatorSentinel(id = manifest.id, sha256 = sha256)),
                    )
                    val collectedWarnings = mutableListOf<ImportWarning>()
                    try {
                        for ((shaderPath, source) in listOf(
                            pathsSpec.high.shader to highSource,
                            pathsSpec.lite.shader to liteSource,
                        )) {
                            when (val glOutcome = shaderValidator.validate(manifest, source, stagingDir, shaderPath)) {
                                is ShaderValidationOutcome.Valid -> collectedWarnings.addAll(
                                    glOutcome.warnings.map { w ->
                                        if (w.file == "scene.frag") w.copy(file = shaderPath) else w
                                    },
                                )
                                is ShaderValidationOutcome.Invalid -> {
                                    val err = if (glOutcome.error.file == "scene.frag") {
                                        glOutcome.error.copy(file = shaderPath)
                                    } else {
                                        glOutcome.error
                                    }
                                    return ImportResult.Failed(err)
                                }
                            }
                        }
                    } finally {
                        paths.validatingSentinelFile.delete()
                    }
                    collectedWarnings
                }

                else -> return ImportResult.Failed(
                    ImportError(
                        code = "E201",
                        stage = Stage.MANIFEST,
                        message = "schema: unsupported manifest schema ${manifest.schema}.",
                        file = "manifest.json",
                        jsonPath = "schema",
                    ),
                )
            }

            // Stage 5: Atomic install or replace confirmation handoff
            return when (val install = store.installFromStaging(stagingDir, manifest.id, replaceExisting = false)) {
                is InstallOutcome.Installed -> {
                    keepStaging = true // stagingDir was moved into packages/<id>
                    ImportResult.Installed(
                        installedPackage = install.installedPackage,
                        warnings = warnings,
                        replaced = false,
                    )
                }
                is InstallOutcome.Replaced -> {
                    keepStaging = true
                    ImportResult.Installed(
                        installedPackage = install.installedPackage,
                        warnings = warnings,
                        replaced = true,
                    )
                }
                is InstallOutcome.AlreadyExists -> {
                    keepStaging = true // handed off to PendingReplace
                    ImportResult.NeedsReplaceConfirmation(
                        existing = install.existing,
                        incoming = manifest,
                        warnings = warnings,
                        pendingInstall = PendingReplace(
                            store = store,
                            stagingDir = stagingDir,
                            id = manifest.id,
                            warnings = warnings,
                        ),
                    )
                }
            }
        } catch (t: Throwable) {
            return ImportResult.Failed(
                ImportError(
                    code = "E700",
                    stage = Stage.TRIAL,
                    message = "Import failed unexpectedly: ${t.message ?: t.javaClass.simpleName}.",
                    rawLog = t.stackTraceToString(),
                ),
            )
        } finally {
            if (!keepStaging) {
                stagingDir.deleteRecursively()
            }
        }
    }

    private fun copyStreamWithCapAndHash(
        input: InputStream,
        target: File,
        maxBytes: Long,
    ): String? {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(16 * 1024)
        var total = 0L
        FileOutputStream(target).use { output ->
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                if (read == 0) continue
                total += read
                if (total > maxBytes) {
                    return null
                }
                digest.update(buffer, 0, read)
                output.write(buffer, 0, read)
            }
            output.flush()
        }
        return bytesToHex(digest.digest())
    }

    companion object {
        fun sha256Hex(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(16 * 1024)
            FileInputStream(file).use { input ->
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    if (read > 0) digest.update(buffer, 0, read)
                }
            }
            return bytesToHex(digest.digest())
        }

        private fun bytesToHex(bytes: ByteArray): String {
            val sb = StringBuilder(bytes.size * 2)
            for (b in bytes) {
                val v = b.toInt() and 0xFF
                sb.append(HEX_CHARS[v ushr 4])
                sb.append(HEX_CHARS[v and 0x0F])
            }
            return sb.toString()
        }

        private val HEX_CHARS = "0123456789abcdef".toCharArray()
    }
}
