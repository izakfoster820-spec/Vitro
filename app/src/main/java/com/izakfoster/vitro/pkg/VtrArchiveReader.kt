package com.izakfoster.vitro.pkg

import com.izakfoster.vitro.pkg.model.ImportError
import com.izakfoster.vitro.pkg.model.Stage
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipException
import java.util.zip.ZipFile

data class ArchiveLimits(
    val maxArchiveBytes: Long = DEFAULT_MAX_ARCHIVE_BYTES,
    val maxUncompressedBytes: Long = DEFAULT_MAX_UNCOMPRESSED_BYTES,
    val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    val maxCompressionRatio: Long = DEFAULT_MAX_COMPRESSION_RATIO,
) {
    companion object {
        const val DEFAULT_MAX_ARCHIVE_BYTES: Long = 64L * 1024L * 1024L
        const val DEFAULT_MAX_UNCOMPRESSED_BYTES: Long = 128L * 1024L * 1024L
        const val DEFAULT_MAX_ENTRIES: Int = 48
        const val DEFAULT_MAX_COMPRESSION_RATIO: Long = 200L
    }
}

sealed interface ArchiveExtractResult {
    data class Success(
        val extractedFiles: Set<String>,
        val totalUncompressedBytes: Long,
    ) : ArchiveExtractResult

    data class Error(val error: ImportError) : ArchiveExtractResult
}

/**
 * Pure JVM secure `.vtr` ZIP archive reader (§2.1, §2.4, Guardrail #1).
 *
 * Uses [ZipFile.entries] (authoritative central directory), rejects raw `..`, leading `/`,
 * and `\` before normalization, tracks normalized names in a `HashSet` to block duplicate
 * entries (`E106`), enforces strict entry whitelist (`E104`), counts real streamed bytes
 * (`E102`, never trusting `ZipEntry.size`), and enforces the 200:1 compression ratio (`E107`)
 * and 48-entry cap (`E103`).
 */
object VtrArchiveReader {
    private val TEXTURE_PATH_REGEX = Regex("^(assets|textures)/[a-z0-9_-]{1,48}\\.(png|webp)$")
    internal val PATH_SHADER_REGEX = Regex("^paths/[a-z0-9_-]{1,48}\\.frag$")
    private val ALLOWED_ROOT_FILES = setOf("manifest.json", "scene.frag", "preview.webp")
    private const val STREAM_BUFFER_SIZE = 16 * 1024

    fun hasZipMagic(file: File): Boolean {
        if (!file.isFile || file.length() < 4L) return false
        val header = ByteArray(4)
        val read = FileInputStream(file).use { it.read(header) }
        if (read < 4) return false
        // PK\x03\x04 (local file header) or PK\x05\x06 (empty archive EOCD)
        val isLocalHeader = header[0] == 0x50.toByte() && header[1] == 0x4B.toByte() &&
            header[2] == 0x03.toByte() && header[3] == 0x04.toByte()
        val isEmptyEocd = header[0] == 0x50.toByte() && header[1] == 0x4B.toByte() &&
            header[2] == 0x05.toByte() && header[3] == 0x06.toByte()
        return isLocalHeader || isEmptyEocd
    }

    fun extract(
        archiveFile: File,
        destinationDir: File,
        limits: ArchiveLimits = ArchiveLimits(),
    ): ArchiveExtractResult {
        if (!archiveFile.isFile) {
            return ArchiveExtractResult.Error(
                ImportError(
                    code = "E100",
                    stage = Stage.ARCHIVE,
                    message = "Archive file does not exist or is unreadable.",
                ),
            )
        }
        val archiveSize = archiveFile.length()
        if (archiveSize > limits.maxArchiveBytes) {
            return ArchiveExtractResult.Error(
                ImportError(
                    code = "E101",
                    stage = Stage.ARCHIVE,
                    message = "Archive size ($archiveSize bytes) exceeds the ${limits.maxArchiveBytes} byte limit.",
                ),
            )
        }
        if (!hasZipMagic(archiveFile)) {
            return ArchiveExtractResult.Error(
                ImportError(
                    code = "E100",
                    stage = Stage.ARCHIVE,
                    message = "File is not a valid .vtr ZIP archive.",
                ),
            )
        }
        if (!destinationDir.exists() && !destinationDir.mkdirs()) {
            return ArchiveExtractResult.Error(
                ImportError(
                    code = "E100",
                    stage = Stage.ARCHIVE,
                    message = "Unable to create staging directory for extraction.",
                ),
            )
        }

        val canonicalDest = destinationDir.canonicalFile
        val seenFiles = HashSet<String>()
        var entryCount = 0
        var totalUncompressed = 0L
        val buffer = ByteArray(STREAM_BUFFER_SIZE)

        try {
            ZipFile(archiveFile).use { zip ->
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    entryCount++
                    if (entryCount > limits.maxEntries) {
                        return ArchiveExtractResult.Error(
                            ImportError(
                                code = "E103",
                                stage = Stage.ARCHIVE,
                                message = "Archive contains more than ${limits.maxEntries} entries.",
                            ),
                        )
                    }

                    val rawName = entry.name
                    if (isUnsafeRawPath(rawName)) {
                        return ArchiveExtractResult.Error(
                            ImportError(
                                code = "E105",
                                stage = Stage.ARCHIVE,
                                message = "Unsafe archive path '$rawName' is not permitted.",
                                file = rawName,
                            ),
                        )
                    }

                    val isDir = entry.isDirectory || rawName.endsWith("/")
                    val normalized = normalizePath(rawName)
                    if (isIgnoredMacOsEntry(normalized)) {
                        continue
                    }

                    if (isDir) {
                        if (normalized != "textures" && normalized != "assets" && normalized != "paths") {
                            return ArchiveExtractResult.Error(
                                ImportError(
                                    code = "E104",
                                    stage = Stage.ARCHIVE,
                                    message = "Disallowed directory '$normalized/' in archive.",
                                    file = normalized,
                                ),
                            )
                        }
                        continue
                    }

                    if (!seenFiles.add(normalized)) {
                        return ArchiveExtractResult.Error(
                            ImportError(
                                code = "E106",
                                stage = Stage.ARCHIVE,
                                message = "Duplicate archive entry '$normalized'.",
                                file = normalized,
                            ),
                        )
                    }

                    if (!isWhitelistedFile(normalized)) {
                        return ArchiveExtractResult.Error(
                            ImportError(
                                code = "E104",
                                stage = Stage.ARCHIVE,
                                message = "Unexpected file '$normalized' is not allowed in a .vtr package.",
                                file = normalized,
                            ),
                        )
                    }

                    val outFile = File(canonicalDest, normalized)
                    val canonicalOut = outFile.canonicalFile
                    if (!canonicalOut.path.startsWith(canonicalDest.path + File.separator)) {
                        return ArchiveExtractResult.Error(
                            ImportError(
                                code = "E105",
                                stage = Stage.ARCHIVE,
                                message = "Entry '$rawName' escapes extraction directory.",
                                file = rawName,
                            ),
                        )
                    }
                    outFile.parentFile?.mkdirs()

                    val maxEntryBytesForRatio = computeRatioCeiling(entry, archiveSize, limits.maxCompressionRatio)
                    var entryBytes = 0L

                    zip.getInputStream(entry).use { input ->
                        FileOutputStream(outFile).use { output ->
                            while (true) {
                                val read = input.read(buffer)
                                if (read < 0) break
                                if (read == 0) continue
                                entryBytes += read
                                totalUncompressed += read

                                if (totalUncompressed > limits.maxUncompressedBytes) {
                                    return ArchiveExtractResult.Error(
                                        ImportError(
                                            code = "E102",
                                            stage = Stage.ARCHIVE,
                                            message = "Total uncompressed archive size exceeds ${limits.maxUncompressedBytes} bytes.",
                                            file = normalized,
                                        ),
                                    )
                                }
                                if (entryBytes > maxEntryBytesForRatio) {
                                    return ArchiveExtractResult.Error(
                                        ImportError(
                                            code = "E107",
                                            stage = Stage.ARCHIVE,
                                            message = "Entry '$normalized' exceeds maximum ${limits.maxCompressionRatio}:1 compression ratio.",
                                            file = normalized,
                                        ),
                                    )
                                }
                                output.write(buffer, 0, read)
                            }
                        }
                    }
                }
            }
        } catch (e: ZipException) {
            return ArchiveExtractResult.Error(
                ImportError(
                    code = "E100",
                    stage = Stage.ARCHIVE,
                    message = "Corrupt or unreadable ZIP archive.",
                    rawLog = e.message,
                ),
            )
        } catch (e: Exception) {
            return ArchiveExtractResult.Error(
                ImportError(
                    code = "E100",
                    stage = Stage.ARCHIVE,
                    message = "Failed to read .vtr archive: ${e.message ?: "I/O error"}.",
                    rawLog = e.stackTraceToString(),
                ),
            )
        }

        if ("manifest.json" !in seenFiles) {
            return ArchiveExtractResult.Error(
                ImportError(
                    code = "E108",
                    stage = Stage.ARCHIVE,
                    message = "Required file 'manifest.json' is missing from the archive.",
                    file = "manifest.json",
                ),
            )
        }
        if ("scene.frag" !in seenFiles && seenFiles.none { PATH_SHADER_REGEX.matches(it) }) {
            return ArchiveExtractResult.Error(
                ImportError(
                    code = "E108",
                    stage = Stage.ARCHIVE,
                    message = "Required shader file ('scene.frag' or 'paths/*.frag') is missing from the archive.",
                    file = "scene.frag",
                ),
            )
        }

        return ArchiveExtractResult.Success(
            extractedFiles = seenFiles,
            totalUncompressedBytes = totalUncompressed,
        )
    }

    private fun isUnsafeRawPath(rawName: String): Boolean {
        if (rawName.isEmpty()) return true
        if (rawName.indexOf('\u0000') >= 0) return true
        if (rawName.startsWith("/")) return true
        if (rawName.indexOf('\\') >= 0) return true
        val segments = rawName.split('/')
        for (segment in segments) {
            if (segment == "..") return true
        }
        return false
    }

    private fun normalizePath(rawName: String): String {
        val parts = rawName.split('/').filter { it.isNotEmpty() && it != "." }
        return parts.joinToString("/")
    }

    private fun isIgnoredMacOsEntry(normalized: String): Boolean {
        if (normalized == "__MACOSX" || normalized.startsWith("__MACOSX/")) return true
        if (normalized == ".DS_Store" || normalized.endsWith("/.DS_Store")) return true
        return false
    }

    private fun isWhitelistedFile(normalized: String): Boolean {
        return normalized in ALLOWED_ROOT_FILES ||
            TEXTURE_PATH_REGEX.matches(normalized) ||
            PATH_SHADER_REGEX.matches(normalized)
    }

    private fun computeRatioCeiling(entry: ZipEntry, archiveSize: Long, maxRatio: Long): Long {
        if (entry.method == ZipEntry.STORED) return Long.MAX_VALUE
        val reported = entry.compressedSize
        val safeCompressed = when {
            reported <= 0L -> 1L
            reported > archiveSize -> archiveSize.coerceAtLeast(1L)
            else -> reported
        }
        val maxMultiplicand = Long.MAX_VALUE / maxRatio.coerceAtLeast(1L)
        return if (safeCompressed >= maxMultiplicand) {
            Long.MAX_VALUE
        } else {
            safeCompressed * maxRatio
        }
    }
}
