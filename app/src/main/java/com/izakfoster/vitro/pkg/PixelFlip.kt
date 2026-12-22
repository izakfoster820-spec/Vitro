package com.izakfoster.vitro.pkg

/**
 * Pure RGBA vertical row flip helper converting OpenGL bottom-left `glReadPixels` output
 * into top-left Android `Bitmap` row order (§2.5, Guardrail #3).
 */
object PixelFlip {
    fun flipVerticalRgba(src: ByteArray, width: Int, height: Int): ByteArray {
        val rowBytes = width * 4
        require(width > 0 && height > 0) { "Invalid dimensions: ${width}x${height}" }
        require(src.size >= rowBytes * height) {
            "Buffer too small: ${src.size} < ${rowBytes * height}"
        }
        val dst = ByteArray(rowBytes * height)
        for (y in 0 until height) {
            val srcOffset = y * rowBytes
            val dstOffset = (height - 1 - y) * rowBytes
            System.arraycopy(src, srcOffset, dst, dstOffset, rowBytes)
        }
        return dst
    }
}
