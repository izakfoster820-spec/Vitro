package com.izakfoster.vitro.gl

import android.opengl.GLES30

/**
 * Built-in Safe renderer (A1, A5, §3.8): renders a quiet obsidian gradient directly to the
 * default framebuffer without requiring offscreen FBOs, textures, or any installed `.vtr` package.
 */
class SafePass private constructor(
    private val program: ShaderProgram,
) {
    fun draw(surfaceWidth: Int, surfaceHeight: Int) {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glViewport(0, 0, surfaceWidth, surfaceHeight)
        program.use()
        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)
    }

    fun release() {
        program.release()
    }

    companion object {
        fun create(): SafePass {
            val compiled = ShaderProgram.compile(SAFE_FRAG)
            return when (compiled) {
                is ShaderCompileResult.Success -> SafePass(compiled.program)
                is ShaderCompileResult.CompileError ->
                    throw IllegalStateException("safe pass compile failed: ${compiled.log}")
                is ShaderCompileResult.LinkError ->
                    throw IllegalStateException("safe pass link failed: ${compiled.log}")
            }
        }

        private const val SAFE_FRAG: String = """#version 300 es
precision highp float;

in vec2 vUv;
out vec4 fragColor;

float interleavedGradientNoise(vec2 p) {
    vec3 magic = vec3(0.06711056, 0.00583715, 52.9829189);
    return fract(magic.z * fract(dot(p, magic.xy)));
}

void main() {
    // Quiet obsidian vertical + subtle radial gradient around #09090B
    vec3 bottom = vec3(0.027, 0.027, 0.035);
    vec3 top    = vec3(0.055, 0.055, 0.075);
    float radial = 1.0 - smoothstep(0.0, 0.95, length(vUv - vec2(0.5, 0.62)));
    vec3 color = mix(bottom, top, smoothstep(0.0, 1.0, vUv.y)) + vec3(0.014, 0.014, 0.022) * radial;

    float dither = (interleavedGradientNoise(gl_FragCoord.xy) - 0.5) / 255.0;
    fragColor = vec4(clamp(color + dither, 0.0, 1.0), 1.0);
}
"""
    }
}
