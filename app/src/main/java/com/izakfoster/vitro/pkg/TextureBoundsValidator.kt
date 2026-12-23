package com.izakfoster.vitro.pkg

import com.izakfoster.vitro.pkg.model.ImportError
import com.izakfoster.vitro.pkg.model.Stage
import com.izakfoster.vitro.pkg.model.TextureSpec
import java.io.File
import java.io.FileInputStream

data class ImageHeaderInfo(
    val format: String,
    val width: Int,
    val height: Int,
    val bitDepth: Int,
)

sealed interface TextureBoundsResult {
    data class Valid(val totalEstimatedBytes: Long) : TextureBoundsResult
    data class Invalid(val error: ImportError) : TextureBoundsResult
}

/**
 * Pure JVM PNG/WebP header & decoded-memory budget validator (§2.4).
 *
 * Inspects image headers BEFORE any full bitmap decode to defeat decompression bombs:
 * - `E601`: width/height > 4096 or > device `GL_MAX_TEXTURE_SIZE`
 * - `E602`: total decoded texture memory (RGBA8, with `x 4/3` when `mipmaps = true`) > 96 MiB
 * - `E603`: unsupported/corrupt image format or > 8-bit/channel PNG
 */
object TextureBoundsValidator {
    const val MAX_CONTRACT_TEXTURE_DIMENSION: Int = 2048
    const val MAX_TEXTURE_FILE_BYTES: Long = 16L * 1024L * 1024L
    const val MAX_TOTAL_DECODED_BYTES: Long = 64L * 1024L * 1024L

    private val PNG_SIGNATURE = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
    )

    /**
     * Resolves [relativePath] safely beneath [packageDir], rejecting absolute paths, backslashes,
     * NUL bytes, `.`/`..`/empty segments, and any canonical escape outside [packageDir].
     */
    fun resolveSafeTextureFile(packageDir: File, relativePath: String): File? {
        if (relativePath.isEmpty()) return null
        if (relativePath.indexOf('\u0000') >= 0) return null
        if (relativePath.startsWith("/")) return null
        if (relativePath.indexOf('\\') >= 0) return null
        val segments = relativePath.split('/')
        for (segment in segments) {
            if (segment.isEmpty() || segment == "." || segment == "..") return null
        }
        return try {
            val canonicalRoot = packageDir.canonicalFile
            val candidate = File(canonicalRoot, relativePath).canonicalFile
            if (!candidate.path.startsWith(canonicalRoot.path + File.separator)) {
                null
            } else {
                candidate
            }
        } catch (_: Exception) {
            null
        }
    }

    fun validate(
        textures: List<TextureSpec>,
        packageDir: File,
        maxTextureSize: Int = MAX_CONTRACT_TEXTURE_DIMENSION,
    ): TextureBoundsResult {
        val effectiveMaxDim = minOf(MAX_CONTRACT_TEXTURE_DIMENSION, maxTextureSize)
        var totalBytes = 0L

        for (tex in textures) {
            val relPath = tex.resolvedPath
            val file = resolveSafeTextureFile(packageDir, relPath)
                ?: return TextureBoundsResult.Invalid(
                    ImportError(
                        code = "E603",
                        stage = Stage.TEXTURE,
                        message = "Unsafe texture path '$relPath'.",
                        file = relPath,
                    ),
                )
            if (!file.isFile) {
                return TextureBoundsResult.Invalid(
                    ImportError(
                        code = "E603",
                        stage = Stage.TEXTURE,
                        message = "Texture file '$relPath' is missing.",
                        file = relPath,
                    ),
                )
            }
            if (file.length() > MAX_TEXTURE_FILE_BYTES) {
                return TextureBoundsResult.Invalid(
                    ImportError(
                        code = "E602",
                        stage = Stage.TEXTURE,
                        message = "Texture file '$relPath' exceeds the 16 MB per-file limit.",
                        file = relPath,
                    ),
                )
            }

            val header = readImageHeader(file)
                ?: return TextureBoundsResult.Invalid(
                    ImportError(
                        code = "E603",
                        stage = Stage.TEXTURE,
                        message = "Texture '$relPath' is not a valid PNG or WebP image.",
                        file = relPath,
                    ),
                )

            if (header.bitDepth > 8) {
                return TextureBoundsResult.Invalid(
                    ImportError(
                        code = "E603",
                        stage = Stage.TEXTURE,
                        message = "Texture '$relPath' uses ${header.bitDepth}-bit channels; only 8-bit/channel PNG/WebP is supported.",
                        file = relPath,
                    ),
                )
            }

            if (header.width <= 0 || header.height <= 0) {
                return TextureBoundsResult.Invalid(
                    ImportError(
                        code = "E603",
                        stage = Stage.TEXTURE,
                        message = "Texture '$relPath' has invalid dimensions (${header.width}x${header.height}).",
                        file = relPath,
                    ),
                )
            }

            if (header.width > effectiveMaxDim || header.height > effectiveMaxDim) {
                return TextureBoundsResult.Invalid(
                    ImportError(
                        code = "E601",
                        stage = Stage.TEXTURE,
                        message = "Texture '$relPath' (${header.width}x${header.height}) exceeds maximum allowed dimension ($effectiveMaxDim px).",
                        file = relPath,
                    ),
                )
            }

            val baseBytes = header.width.toLong() * header.height.toLong() * 4L
            val estimatedBytes = if (tex.resolvedMipmaps) {
                (baseBytes * 4L + 2L) / 3L
            } else {
                baseBytes
            }
            totalBytes += estimatedBytes
            if (totalBytes > MAX_TOTAL_DECODED_BYTES) {
                return TextureBoundsResult.Invalid(
                    ImportError(
                        code = "E602",
                        stage = Stage.TEXTURE,
                        message = "Total decoded texture memory exceeds the 64 MB budget at '$relPath'.",
                        file = relPath,
                    ),
                )
            }
        }

        return TextureBoundsResult.Valid(totalBytes)
    }

    internal fun readImageHeader(file: File): ImageHeaderInfo? {
        val header = ByteArray(32)
        val read = FileInputStream(file).use { it.read(header) }
        if (read < 24) return null

        if (matchesPngSignature(header)) {
            return parsePngHeader(header, read)
        }
        if (matchesWebpSignature(header)) {
            return parseWebpHeader(header, read)
        }
        return null
    }

    private fun matchesPngSignature(bytes: ByteArray): Boolean {
        for (i in PNG_SIGNATURE.indices) {
            if (bytes[i] != PNG_SIGNATURE[i]) return false
        }
        return true
    }

    private fun parsePngHeader(bytes: ByteArray, length: Int): ImageHeaderInfo? {
        if (length < 26) return null
        val chunkLen = readBe32(bytes, 8)
        if (chunkLen < 13) return null
        if (bytes[12] != 'I'.code.toByte() || bytes[13] != 'H'.code.toByte() ||
            bytes[14] != 'D'.code.toByte() || bytes[15] != 'R'.code.toByte()
        ) {
            return null
        }
        val width = readBe32(bytes, 16)
        val height = readBe32(bytes, 20)
        val bitDepth = bytes[24].toInt() and 0xFF
        val colorType = bytes[25].toInt() and 0xFF
        if (bitDepth !in setOf(1, 2, 4, 8, 16)) return null
        if (colorType !in setOf(0, 2, 3, 4, 6)) return null
        return ImageHeaderInfo(format = "PNG", width = width, height = height, bitDepth = bitDepth)
    }

    private fun matchesWebpSignature(bytes: ByteArray): Boolean {
        return bytes[0] == 'R'.code.toByte() && bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() && bytes[3] == 'F'.code.toByte() &&
            bytes[8] == 'W'.code.toByte() && bytes[9] == 'E'.code.toByte() &&
            bytes[10] == 'B'.code.toByte() && bytes[11] == 'P'.code.toByte()
    }

    private fun parseWebpHeader(bytes: ByteArray, length: Int): ImageHeaderInfo? {
        val chunk = String(bytes, 12, 4, Charsets.US_ASCII)
        return when (chunk) {
            "VP8 " -> {
                if (length < 30) return null
                // VP8 keyframe start code at bytes 23..25: 0x9D 0x01 0x2A
                if ((bytes[23].toInt() and 0xFF) != 0x9D ||
                    (bytes[24].toInt() and 0xFF) != 0x01 ||
                    (bytes[25].toInt() and 0xFF) != 0x2A
                ) {
                    return null
                }
                val width = readLe16(bytes, 26) and 0x3FFF
                val height = readLe16(bytes, 28) and 0x3FFF
                ImageHeaderInfo(format = "WEBP", width = width, height = height, bitDepth = 8)
            }
            "VP8L" -> {
                if (length < 25) return null
                if ((bytes[20].toInt() and 0xFF) != 0x2F) return null
                val bits = readLe32(bytes, 21)
                val width = (bits and 0x3FFF) + 1
                val height = ((bits ushr 14) and 0x3FFF) + 1
                ImageHeaderInfo(format = "WEBP", width = width, height = height, bitDepth = 8)
            }
            "VP8X" -> {
                if (length < 30) return null
                val width = readLe24(bytes, 24) + 1
                val height = readLe24(bytes, 27) + 1
                ImageHeaderInfo(format = "WEBP", width = width, height = height, bitDepth = 8)
            }
            else -> null
        }
    }

    private fun readBe32(b: ByteArray, offset: Int): Int =
        ((b[offset].toInt() and 0xFF) shl 24) or
            ((b[offset + 1].toInt() and 0xFF) shl 16) or
            ((b[offset + 2].toInt() and 0xFF) shl 8) or
            (b[offset + 3].toInt() and 0xFF)

    private fun readLe16(b: ByteArray, offset: Int): Int =
        (b[offset].toInt() and 0xFF) or ((b[offset + 1].toInt() and 0xFF) shl 8)

    private fun readLe24(b: ByteArray, offset: Int): Int =
        (b[offset].toInt() and 0xFF) or
            ((b[offset + 1].toInt() and 0xFF) shl 8) or
            ((b[offset + 2].toInt() and 0xFF) shl 16)

    private fun readLe32(b: ByteArray, offset: Int): Int =
        (b[offset].toInt() and 0xFF) or
            ((b[offset + 1].toInt() and 0xFF) shl 8) or
            ((b[offset + 2].toInt() and 0xFF) shl 16) or
            ((b[offset + 3].toInt() and 0xFF) shl 24)
}
