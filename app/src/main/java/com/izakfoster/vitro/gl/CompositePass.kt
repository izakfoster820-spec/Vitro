package com.izakfoster.vitro.gl

import android.opengl.GLES30
import com.izakfoster.vitro.pkg.model.PostSpec
import com.izakfoster.vitro.pkg.model.TonemapMode

/**
 * Native-resolution composite pass (§3.5, B2, B5):
 * `c = exposure * (scene + bloom * intensity)` -> ACES (Hill fit) or Filmic (Hable) ->
 * linear-to-sRGB encode -> +/-0.5/255 interleaved-gradient-noise dither -> default framebuffer.
 */
class CompositePass private constructor(
    private val program: ShaderProgram,
) {
    private val uScene = program.uniformLocation("uScene")
    private val uBloom = program.uniformLocation("uBloom")
    private val uExposure = program.uniformLocation("uExposure")
    private val uBloomIntensity = program.uniformLocation("uBloomIntensity")
    private val uTonemapMode = program.uniformLocation("uTonemapMode")

    fun execute(
        surfaceWidth: Int,
        surfaceHeight: Int,
        sceneTextureId: Int,
        bloomTextureId: Int,
        post: PostSpec,
        targetFboId: Int = 0,
    ) {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, targetFboId)
        GLES30.glViewport(0, 0, surfaceWidth, surfaceHeight)

        program.use()

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, sceneTextureId)
        program.setInt(uScene, 0)

        val effectiveBloomIntensity = if (bloomTextureId != 0 && post.bloom.enabled) {
            post.bloom.intensity.coerceAtLeast(0f)
        } else {
            0f
        }
        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(
            GLES30.GL_TEXTURE_2D,
            if (effectiveBloomIntensity > 0f) bloomTextureId else sceneTextureId,
        )
        program.setInt(uBloom, 1)

        program.setFloat(uExposure, post.exposure.coerceAtLeast(0f))
        program.setFloat(uBloomIntensity, effectiveBloomIntensity)
        program.setInt(
            uTonemapMode,
            when (post.tonemap) {
                TonemapMode.ACES -> 0
                TonemapMode.FILMIC -> 1
            },
        )

        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
    }

    fun release() {
        program.release()
    }

    companion object {
        fun create(): CompositePass {
            val compiled = ShaderProgram.compile(COMPOSITE_FRAG)
            return when (compiled) {
                is ShaderCompileResult.Success -> CompositePass(compiled.program)
                is ShaderCompileResult.CompileError ->
                    throw IllegalStateException("composite compile failed: ${compiled.log}")
                is ShaderCompileResult.LinkError ->
                    throw IllegalStateException("composite link failed: ${compiled.log}")
            }
        }

        private const val COMPOSITE_FRAG: String = """#version 300 es
precision highp float;

uniform sampler2D uScene;
uniform sampler2D uBloom;
uniform float uExposure;
uniform float uBloomIntensity;
uniform int uTonemapMode;

in vec2 vUv;
out vec4 fragColor;

float sanitizeChannel(float v) {
    if (isnan(v) || isinf(v) || !(v >= 0.0)) {
        return 0.0;
    }
    return min(v, 64.0);
}

vec3 sanitize(vec3 c) {
    return vec3(sanitizeChannel(c.r), sanitizeChannel(c.g), sanitizeChannel(c.b));
}

// Stephen Hill ACES RRT + ODT fit (column-major GLSL mat3)
vec3 tonemapAcesHill(vec3 color) {
    const mat3 ACESInputMat = mat3(
        0.59719, 0.07600, 0.02840,
        0.35458, 0.90834, 0.13383,
        0.04823, 0.01566, 0.83777
    );
    const mat3 ACESOutputMat = mat3(
         1.60475, -0.10208, -0.00327,
        -0.53108,  1.10813, -0.07276,
        -0.07367, -0.00605,  1.07602
    );
    vec3 v = ACESInputMat * color;
    vec3 a = v * (v + 0.0245786) - 0.000090537;
    vec3 b = v * (0.983729 * v + 0.4329510) + 0.238081;
    v = a / b;
    return clamp(ACESOutputMat * v, 0.0, 1.0);
}

// John Hable filmic curve
vec3 hablePartial(vec3 x) {
    const float A = 0.15;
    const float B = 0.50;
    const float C = 0.10;
    const float D = 0.20;
    const float E = 0.02;
    const float F = 0.30;
    return ((x * (A * x + C * B) + D * E) / (x * (A * x + B) + D * F)) - E / F;
}

vec3 tonemapFilmicHable(vec3 color) {
    const float exposureBias = 2.0;
    const float W = 11.2;
    vec3 curr = hablePartial(color * exposureBias);
    vec3 whiteScale = vec3(1.0) / hablePartial(vec3(W));
    return clamp(curr * whiteScale, 0.0, 1.0);
}

vec3 linearToSrgb(vec3 c) {
    vec3 lo = c * 12.92;
    vec3 hi = 1.055 * pow(max(c, vec3(0.0)), vec3(1.0 / 2.4)) - 0.055;
    return mix(lo, hi, step(vec3(0.0031308), c));
}

float interleavedGradientNoise(vec2 p) {
    vec3 magic = vec3(0.06711056, 0.00583715, 52.9829189);
    return fract(magic.z * fract(dot(p, magic.xy)));
}

void main() {
    vec3 scene = sanitize(texture(uScene, vUv).rgb);
    vec3 bloom = (uBloomIntensity > 0.0) ? sanitize(texture(uBloom, vUv).rgb) : vec3(0.0);
    vec3 hdr = uExposure * (scene + bloom * uBloomIntensity);

    vec3 mapped = (uTonemapMode == 1) ? tonemapFilmicHable(hdr) : tonemapAcesHill(hdr);
    vec3 srgb = linearToSrgb(mapped);

    float dither = (interleavedGradientNoise(gl_FragCoord.xy) - 0.5) / 255.0;
    fragColor = vec4(clamp(srgb + dither, 0.0, 1.0), 1.0);
}
"""
    }
}
