package com.izakfoster.vitro.ui.common

import android.graphics.ImageDecoder
import android.util.LruCache
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Small `ImageDecoder`-backed LRU cache for installed package `preview.webp` thumbnails.
 * Zero third-party image loaders (Coil/Glide forbidden per §7).
 */
class ThumbnailCache(maxSizeKb: Int = DEFAULT_MAX_SIZE_KB) {

    private val cache = object : LruCache<String, ImageBitmap>(maxSizeKb) {
        override fun sizeOf(key: String, value: ImageBitmap): Int {
            return ((value.width.toLong() * value.height.toLong() * 4L) / 1024L)
                .toInt()
                .coerceAtLeast(1)
        }
    }

    /**
     * Synchronous memory-cache lookup so composable tiles paint cached thumbnails on frame 0
     * without flashing a placeholder on tab switches or recomposition.
     */
    fun getCached(previewFile: File?): ImageBitmap? {
        if (previewFile == null) return null
        val key = cacheKey(previewFile)
        return synchronized(cache) {
            cache.get(key)
        }
    }

    suspend fun load(previewFile: File): ImageBitmap? = withContext(Dispatchers.IO) {
        if (!previewFile.isFile) return@withContext null
        val key = cacheKey(previewFile)
        synchronized(cache) {
            cache.get(key)
        }?.let { return@withContext it }

        val decoded = decodeThumbnail(previewFile) ?: return@withContext null
        synchronized(cache) {
            cache.put(key, decoded)
        }
        decoded
    }

    fun evictForPackage(packageId: String) {
        val marker = "${File.separator}packages${File.separator}$packageId${File.separator}"
        synchronized(cache) {
            val keysToRemove = cache.snapshot().keys.filter { it.contains(marker) }
            for (key in keysToRemove) {
                cache.remove(key)
            }
        }
    }

    fun clear() {
        synchronized(cache) {
            cache.evictAll()
        }
    }

    private fun cacheKey(file: File): String =
        "${file.absolutePath}:${file.lastModified()}:${file.length()}"

    private fun decodeThumbnail(file: File): ImageBitmap? {
        return try {
            val source = ImageDecoder.createSource(file)
            val bitmap = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val width = info.size.width
                val height = info.size.height
                val longEdge = maxOf(width, height)
                if (longEdge > MAX_LONG_EDGE_PX) {
                    val scale = MAX_LONG_EDGE_PX.toFloat() / longEdge.toFloat()
                    decoder.setTargetSize(
                        (width * scale).toInt().coerceAtLeast(1),
                        (height * scale).toInt().coerceAtLeast(1),
                    )
                }
            }
            bitmap.asImageBitmap()
        } catch (_: Throwable) {
            null
        }
    }

    companion object {
        const val DEFAULT_MAX_SIZE_KB: Int = 16 * 1024
        private const val MAX_LONG_EDGE_PX: Int = 720
    }
}
