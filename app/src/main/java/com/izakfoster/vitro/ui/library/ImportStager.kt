package com.izakfoster.vitro.ui.library

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import com.izakfoster.vitro.core.VitroPaths
import com.izakfoster.vitro.pkg.ArchiveLimits
import com.izakfoster.vitro.pkg.VtrArchiveReader
import com.izakfoster.vitro.pkg.model.ImportError
import com.izakfoster.vitro.pkg.model.Stage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import java.util.zip.ZipFile

sealed interface StagedImportItem {
    val displayName: String

    data class Ready(
        override val displayName: String,
        val tempFile: File,
    ) : StagedImportItem

    data class PreFailed(
        override val displayName: String,
        val error: ImportError,
    ) : StagedImportItem
}

/**
 * Immediately copies incoming `content://` or `file://` URIs into `cacheDir/import/`
 * while URI permissions are still alive, enforces the 64 MB cap, and sniffs ZIP magic
 * plus `manifest.json` presence so non-`.vtr` files get a clear error.
 */
object ImportStager {

    suspend fun stageUris(
        contentResolver: ContentResolver,
        uris: List<Uri>,
        paths: VitroPaths,
        maxArchiveBytes: Long = ArchiveLimits.DEFAULT_MAX_ARCHIVE_BYTES,
    ): List<StagedImportItem> = withContext(Dispatchers.IO) {
        paths.importCacheDir.mkdirs()
        uris.map { uri -> stageSingleUri(contentResolver, uri, paths, maxArchiveBytes) }
    }

    private fun stageSingleUri(
        contentResolver: ContentResolver,
        uri: Uri,
        paths: VitroPaths,
        maxArchiveBytes: Long,
    ): StagedImportItem {
        val displayName = resolveDisplayName(contentResolver, uri)
        val tempFile = paths.importCacheFile(UUID.randomUUID().toString())
        try {
            val copiedOk = copyUriWithCap(contentResolver, uri, tempFile, maxArchiveBytes)
            if (!copiedOk) {
                tempFile.delete()
                return StagedImportItem.PreFailed(
                    displayName = displayName,
                    error = ImportError(
                        code = "E101",
                        stage = Stage.ARCHIVE,
                        message = "File exceeds the ${maxArchiveBytes / (1024L * 1024L)} MB package size limit.",
                        file = displayName,
                    ),
                )
            }

            if (!VtrArchiveReader.hasZipMagic(tempFile)) {
                tempFile.delete()
                return StagedImportItem.PreFailed(
                    displayName = displayName,
                    error = ImportError(
                        code = "E100",
                        stage = Stage.ARCHIVE,
                        message = "This file is not a valid Vitro (.vtr) package.",
                        file = displayName,
                    ),
                )
            }

            val hasManifest = try {
                ZipFile(tempFile).use { zip ->
                    zip.getEntry("manifest.json") != null
                }
            } catch (_: Throwable) {
                tempFile.delete()
                return StagedImportItem.PreFailed(
                    displayName = displayName,
                    error = ImportError(
                        code = "E100",
                        stage = Stage.ARCHIVE,
                        message = "This file is corrupted or is not a valid Vitro (.vtr) archive.",
                        file = displayName,
                    ),
                )
            }

            if (!hasManifest) {
                tempFile.delete()
                return StagedImportItem.PreFailed(
                    displayName = displayName,
                    error = ImportError(
                        code = "E100",
                        stage = Stage.ARCHIVE,
                        message = "This archive is not a Vitro (.vtr) package (missing manifest.json).",
                        file = displayName,
                    ),
                )
            }

            return StagedImportItem.Ready(displayName = displayName, tempFile = tempFile)
        } catch (t: Throwable) {
            tempFile.delete()
            return StagedImportItem.PreFailed(
                displayName = displayName,
                error = ImportError(
                    code = "E100",
                    stage = Stage.ARCHIVE,
                    message = "Unable to read the selected file.",
                    file = displayName,
                    rawLog = t.message,
                ),
            )
        }
    }

    private fun copyUriWithCap(
        contentResolver: ContentResolver,
        uri: Uri,
        target: File,
        maxArchiveBytes: Long,
    ): Boolean {
        val input = contentResolver.openInputStream(uri)
            ?: throw IllegalStateException("ContentResolver returned null InputStream for $uri")
        val buffer = ByteArray(16 * 1024)
        var total = 0L
        input.use { stream ->
            FileOutputStream(target).use { output ->
                while (true) {
                    val read = stream.read(buffer)
                    if (read < 0) break
                    if (read == 0) continue
                    total += read
                    if (total > maxArchiveBytes) {
                        return false
                    }
                    output.write(buffer, 0, read)
                }
                output.flush()
            }
        }
        return true
    }

    private fun resolveDisplayName(contentResolver: ContentResolver, uri: Uri): String {
        val queried = try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (index >= 0) cursor.getString(index) else null
                    } else {
                        null
                    }
                }
        } catch (_: Throwable) {
            null
        }
        return queried?.takeIf { it.isNotBlank() }
            ?: uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
            ?: "package.vtr"
    }
}
