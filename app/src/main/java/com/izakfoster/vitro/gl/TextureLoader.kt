package com.izakfoster.vitro.gl

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ColorSpace
import android.opengl.GLES30
import com.izakfoster.vitro.pkg.model.LoadedTexture
import com.izakfoster.vitro.pkg.model.TextureColorSpace
import com.izakfoster.vitro.pkg.model.TextureFilter
import com.izakfoster.vitro.pkg.model.TextureSpec
import com.izakfoster.vitro.pkg.model.TextureWrap
import java.nio.ByteBuffer
import java.nio.ByteOrder

class DecodedTexture(
    val spec: TextureSpec,
    val width: Int,
    val height: Int,
    val pixels: ByteBuffer,
)

data class UploadedTexture(
    val uniform: String,
    val textureId: Int,
    val width: Int,
    val height: Int,
    val slot: Int? = null,
)

/**
 * Decodes PNG/WebP textures unpremultiplied on CPU and uploads them via direct [ByteBuffer] +
 * [GLES30.glTexImage2D] with explicit sized internal formats (`GL_SRGB8_ALPHA8` / `GL_RGBA8`)
 * (§2.4, §3.5). Never uses `GLUtils.texImage2D`.
 */
object TextureLoader {

    fun decode(loaded: LoadedTexture, maxTextureSize: Int): DecodedTexture {
        val relPath = loaded.spec.resolvedPath
        val bounds = BitmapFactory.Options().apply {
            inJustDecodeBounds = true
        }
        BitmapFactory.decodeFile(loaded.absolutePath, bounds)
        val width = bounds.outWidth
        val height = bounds.outHeight
        require(width > 0 && height > 0) {
            "Failed to decode texture bounds: $relPath"
        }
        require(width <= maxTextureSize && height <= maxTextureSize) {
            "Texture $relPath (${width}x${height}) exceeds GL_MAX_TEXTURE_SIZE ($maxTextureSize)"
        }

        val decodeOptions = BitmapFactory.Options().apply {
            inScaled = false
            inPremultiplied = false
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inPreferredColorSpace = when (loaded.spec.colorSpace) {
                TextureColorSpace.LINEAR -> null
                TextureColorSpace.SRGB -> ColorSpace.get(ColorSpace.Named.SRGB)
            }
        }

        val bitmap = BitmapFactory.decodeFile(loaded.absolutePath, decodeOptions)
            ?: throw IllegalArgumentException("Failed to decode texture bitmap: $relPath")

        try {
            require(bitmap.config == Bitmap.Config.ARGB_8888) {
                "Unsupported bitmap config ${bitmap.config} for $relPath"
            }
            val buffer = ByteBuffer.allocateDirect(bitmap.byteCount)
                .order(ByteOrder.nativeOrder())
            bitmap.copyPixelsToBuffer(buffer)
            buffer.rewind()
            return DecodedTexture(
                spec = loaded.spec,
                width = bitmap.width,
                height = bitmap.height,
                pixels = buffer,
            )
        } finally {
            bitmap.recycle()
        }
    }

    fun upload(decoded: DecodedTexture): UploadedTexture {
        val texIds = IntArray(1)
        GLES30.glGenTextures(1, texIds, 0)
        val texId = texIds[0]
        check(texId != 0) { "glGenTextures returned 0" }

        val useMipmaps = decoded.spec.resolvedMipmaps
        val internalFormat = when (decoded.spec.colorSpace) {
            TextureColorSpace.SRGB -> GLES30.GL_SRGB8_ALPHA8
            TextureColorSpace.LINEAR -> GLES30.GL_RGBA8
        }
        val wrapMode = when (decoded.spec.wrap) {
            TextureWrap.REPEAT -> GLES30.GL_REPEAT
            TextureWrap.CLAMP -> GLES30.GL_CLAMP_TO_EDGE
            TextureWrap.MIRROR -> GLES30.GL_MIRRORED_REPEAT
        }
        val minFilter = when (decoded.spec.filter) {
            TextureFilter.LINEAR -> if (useMipmaps) {
                GLES30.GL_LINEAR_MIPMAP_LINEAR
            } else {
                GLES30.GL_LINEAR
            }
            TextureFilter.NEAREST -> if (useMipmaps) {
                GLES30.GL_NEAREST_MIPMAP_NEAREST
            } else {
                GLES30.GL_NEAREST
            }
        }
        val magFilter = when (decoded.spec.filter) {
            TextureFilter.LINEAR -> GLES30.GL_LINEAR
            TextureFilter.NEAREST -> GLES30.GL_NEAREST
        }

        decoded.pixels.rewind()
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texId)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 4)
        GLES30.glTexImage2D(
            GLES30.GL_TEXTURE_2D,
            0,
            internalFormat,
            decoded.width,
            decoded.height,
            0,
            GLES30.GL_RGBA,
            GLES30.GL_UNSIGNED_BYTE,
            decoded.pixels,
        )
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, wrapMode)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, wrapMode)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, minFilter)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, magFilter)
        if (useMipmaps) {
            GLES30.glGenerateMipmap(GLES30.GL_TEXTURE_2D)
        }
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)

        return UploadedTexture(
            uniform = decoded.spec.resolvedUniform,
            textureId = texId,
            width = decoded.width,
            height = decoded.height,
            slot = decoded.spec.slot,
        )
    }

    fun loadAndUpload(loaded: LoadedTexture, maxTextureSize: Int): UploadedTexture {
        val decoded = decode(loaded, maxTextureSize)
        return upload(decoded)
    }

    fun deleteAll(textures: List<UploadedTexture>) {
        if (textures.isEmpty()) return
        val ids = IntArray(textures.size) { textures[it].textureId }
        GLES30.glDeleteTextures(ids.size, ids, 0)
    }
}
