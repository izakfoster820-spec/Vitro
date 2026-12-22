package com.izakfoster.vitro.pkg

import org.junit.Assert.assertArrayEquals
import org.junit.Test

class PixelFlipTest {

    @Test
    fun flipsRgbaRowsVerticallyWithoutAlteringPixelChannelOrder() {
        // 2x3 image:
        // row 0 (OpenGL bottom): red, green
        // row 1 (middle):        white, gray
        // row 2 (OpenGL top):    blue, yellow
        val src = byteArrayOf(
            // y = 0
            255.toByte(), 0, 0, 255.toByte(),
            0, 255.toByte(), 0, 255.toByte(),
            // y = 1
            255.toByte(), 255.toByte(), 255.toByte(), 255.toByte(),
            128.toByte(), 128.toByte(), 128.toByte(), 255.toByte(),
            // y = 2
            0, 0, 255.toByte(), 255.toByte(),
            255.toByte(), 255.toByte(), 0, 255.toByte(),
        )

        val flipped = PixelFlip.flipVerticalRgba(src, width = 2, height = 3)

        val expected = byteArrayOf(
            // Bitmap top row = OpenGL row 2
            0, 0, 255.toByte(), 255.toByte(),
            255.toByte(), 255.toByte(), 0, 255.toByte(),
            // Bitmap middle row = OpenGL row 1
            255.toByte(), 255.toByte(), 255.toByte(), 255.toByte(),
            128.toByte(), 128.toByte(), 128.toByte(), 255.toByte(),
            // Bitmap bottom row = OpenGL row 0
            255.toByte(), 0, 0, 255.toByte(),
            0, 255.toByte(), 0, 255.toByte(),
        )
        assertArrayEquals(expected, flipped)
    }
}
