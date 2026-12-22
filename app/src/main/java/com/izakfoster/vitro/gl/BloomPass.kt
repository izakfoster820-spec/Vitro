package com.izakfoster.vitro.gl

import android.opengl.GLES30
import com.izakfoster.vitro.pkg.model.BloomSpec

/**
 * Dual-Kawase HDR bloom pass (§3.4, §3.5, B4, B5):
 * - Prefilter + downsample 0: 13-tap firefly-resistant downsample with per-tap NaN/Inf
 *   sanitization, `[0, 64]` clamp, and soft-knee threshold (`1x -> 1/2x`).
 * - Downsample `1..N-1`: 5-tap Dual-Kawase down with exact per-level `uTexelSize = 1 / srcSize`.
 * - Upsample `N-1..1 -> N-2..0`: 8-tap Dual-Kawase up blended with the level above by `radius`.
 *
 * Total passes: `2N - 1` (`5` Battery / `9` Balanced / `11` Ultra).
 */
class BloomPass private constructor(
    private val prefilterProgram: ShaderProgram,
    private val downsampleProgram: ShaderProgram,
    private val upsampleProgram: ShaderProgram,
) {
    private val preSource = prefilterProgram.uniformLocation("uSource")
    private val preTexelSize = prefilterProgram.uniformLocation("uTexelSize")
    private val preThreshold = prefilterProgram.uniformLocation("uThreshold")
    private val preKnee = prefilterProgram.uniformLocation("uKnee")

    private val downSource = downsampleProgram.uniformLocation("uSource")
    private val downTexelSize = downsampleProgram.uniformLocation("uTexelSize")

    private val upLowRes = upsampleProgram.uniformLocation("uLowRes")
    private val upHighRes = upsampleProgram.uniformLocation("uHighRes")
    private val upTexelSize = upsampleProgram.uniformLocation("uTexelSize")
    private val upRadius = upsampleProgram.uniformLocation("uRadius")

    /**
     * Executes the Dual-Kawase bloom pyramid and returns the texture ID of the final
     * half-resolution bloom result, or `0` if bloom is disabled / intensity == 0.
     */
    fun execute(targets: HdrTargets, bloom: BloomSpec): Int {
        if (!bloom.enabled || bloom.intensity <= 0f) return 0
        val scene = targets.sceneTarget ?: return 0
        val downTargets = targets.bloomDownTargets
        val upTargets = targets.bloomUpTargets
        if (downTargets.isEmpty()) return 0

        // §3.3: LDR fallback scales bloom threshold by 0.8 since scene radiance is clipped at 1.0.
        val effectiveThreshold = if (targets.activeFormat.isHdr) {
            bloom.threshold
        } else {
            bloom.threshold * LDR_THRESHOLD_SCALE
        }

        // Pass 0: Prefilter + 13-tap downsample (scene -> down[0])
        val firstDown = downTargets[0]
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, firstDown.fboId)
        GLES30.glViewport(0, 0, firstDown.width, firstDown.height)
        prefilterProgram.use()
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, scene.textureId)
        prefilterProgram.setInt(preSource, 0)
        prefilterProgram.setVec2(preTexelSize, 1f / scene.width.toFloat(), 1f / scene.height.toFloat())
        prefilterProgram.setFloat(preThreshold, effectiveThreshold.coerceAtLeast(0f))
        prefilterProgram.setFloat(preKnee, bloom.knee.coerceIn(0f, 1f))
        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)

        // Passes 1..N-1: 5-tap Dual-Kawase downsample
        downsampleProgram.use()
        downsampleProgram.setInt(downSource, 0)
        for (i in 1 until downTargets.size) {
            val src = downTargets[i - 1]
            val dst = downTargets[i]
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, dst.fboId)
            GLES30.glViewport(0, 0, dst.width, dst.height)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, src.textureId)
            downsampleProgram.setVec2(downTexelSize, 1f / src.width.toFloat(), 1f / src.height.toFloat())
            GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)
        }

        if (upTargets.isEmpty()) {
            return firstDown.textureId
        }

        // Passes N-1..1 -> N-2..0: 8-tap Dual-Kawase upsample blended with down[i - 1] by radius
        upsampleProgram.use()
        upsampleProgram.setInt(upLowRes, 0)
        upsampleProgram.setInt(upHighRes, 1)
        upsampleProgram.setFloat(upRadius, bloom.radius.coerceIn(0f, 1f))

        for (i in downTargets.lastIndex downTo 1) {
            val lowSrc = if (i == downTargets.lastIndex) downTargets[i] else upTargets[i]
            val highSrc = downTargets[i - 1]
            val dst = upTargets[i - 1]

            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, dst.fboId)
            GLES30.glViewport(0, 0, dst.width, dst.height)

            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, lowSrc.textureId)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, highSrc.textureId)

            upsampleProgram.setVec2(
                upTexelSize,
                1f / lowSrc.width.toFloat(),
                1f / lowSrc.height.toFloat(),
            )
            GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)

            // Both inputs have finished their final read; invalidate to save tile write-back.
            targets.invalidate(lowSrc)
            targets.invalidate(highSrc)
        }

        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)

        return upTargets[0].textureId
    }

    fun release() {
        prefilterProgram.release()
        downsampleProgram.release()
        upsampleProgram.release()
    }

    companion object {
        private const val LDR_THRESHOLD_SCALE: Float = 0.8f

        fun create(): BloomPass {
            val prefilter = compileOrThrow("bloom_prefilter", PREFILTER_DOWN_FRAG)
            val down = try {
                compileOrThrow("bloom_down", KAWASE_DOWN_FRAG)
            } catch (t: Throwable) {
                prefilter.release()
                throw t
            }
            val up = try {
                compileOrThrow("bloom_up", KAWASE_UP_FRAG)
            } catch (t: Throwable) {
                prefilter.release()
                down.release()
                throw t
            }
            return BloomPass(prefilter, down, up)
        }

        private fun compileOrThrow(name: String, frag: String): ShaderProgram {
            return when (val res = ShaderProgram.compile(frag)) {
                is ShaderCompileResult.Success -> res.program
                is ShaderCompileResult.CompileError ->
                    throw IllegalStateException("$name compile failed: ${res.log}")
                is ShaderCompileResult.LinkError ->
                    throw IllegalStateException("$name link failed: ${res.log}")
            }
        }

        private const val PREFILTER_DOWN_FRAG: String = """#version 300 es
precision highp float;

uniform sampler2D uSource;
uniform vec2 uTexelSize;
uniform float uThreshold;
uniform float uKnee;

in vec2 vUv;
out vec4 fragColor;

float sanitizeChannel(float v) {
    if (isnan(v) || isinf(v) || !(v >= 0.0)) {
        return 0.0;
    }
    return min(v, 64.0);
}

vec3 sampleSanitized(vec2 uv) {
    vec3 c = texture(uSource, uv).rgb;
    vec3 safe = vec3(sanitizeChannel(c.r), sanitizeChannel(c.g), sanitizeChannel(c.b));
    float brightness = max(safe.r, max(safe.g, safe.b));
    float knee = uThreshold * uKnee + 1e-5;
    float soft = clamp(brightness - uThreshold + knee, 0.0, 2.0 * knee);
    soft = (soft * soft) / (4.0 * knee);
    float contrib = max(soft, brightness - uThreshold) / max(brightness, 1e-5);
    return safe * max(contrib, 0.0);
}

void main() {
    vec2 t = uTexelSize;
    vec3 a = sampleSanitized(vUv + vec2(-2.0 * t.x,  2.0 * t.y));
    vec3 b = sampleSanitized(vUv + vec2( 0.0,        2.0 * t.y));
    vec3 c = sampleSanitized(vUv + vec2( 2.0 * t.x,  2.0 * t.y));

    vec3 d = sampleSanitized(vUv + vec2(-t.x,        t.y));
    vec3 e = sampleSanitized(vUv + vec2( t.x,        t.y));

    vec3 f = sampleSanitized(vUv + vec2(-2.0 * t.x,  0.0));
    vec3 g = sampleSanitized(vUv);
    vec3 h = sampleSanitized(vUv + vec2( 2.0 * t.x,  0.0));

    vec3 i = sampleSanitized(vUv + vec2(-t.x,       -t.y));
    vec3 j = sampleSanitized(vUv + vec2( t.x,       -t.y));

    vec3 k = sampleSanitized(vUv + vec2(-2.0 * t.x, -2.0 * t.y));
    vec3 l = sampleSanitized(vUv + vec2( 0.0,       -2.0 * t.y));
    vec3 m = sampleSanitized(vUv + vec2( 2.0 * t.x, -2.0 * t.y));

    vec3 color = g * 0.125;
    color += (a + c + k + m) * 0.03125;
    color += (b + f + h + l) * 0.0625;
    color += (d + e + i + j) * 0.125;

    fragColor = vec4(color, 1.0);
}
"""

        private const val KAWASE_DOWN_FRAG: String = """#version 300 es
precision highp float;

uniform sampler2D uSource;
uniform vec2 uTexelSize;

in vec2 vUv;
out vec4 fragColor;

void main() {
    vec2 t = uTexelSize;
    vec3 sum = texture(uSource, vUv).rgb * 4.0;
    sum += texture(uSource, vUv - t).rgb;
    sum += texture(uSource, vUv + t).rgb;
    sum += texture(uSource, vUv + vec2( t.x, -t.y)).rgb;
    sum += texture(uSource, vUv + vec2(-t.x,  t.y)).rgb;
    fragColor = vec4(sum * 0.125, 1.0);
}
"""

        private const val KAWASE_UP_FRAG: String = """#version 300 es
precision highp float;

uniform sampler2D uLowRes;
uniform sampler2D uHighRes;
uniform vec2 uTexelSize;
uniform float uRadius;

in vec2 vUv;
out vec4 fragColor;

void main() {
    vec2 t = uTexelSize;
    vec2 ht = t * 0.5;

    vec3 up = texture(uLowRes, vUv + vec2(-t.x, 0.0)).rgb;
    up += texture(uLowRes, vUv + vec2( t.x, 0.0)).rgb;
    up += texture(uLowRes, vUv + vec2(0.0,  t.y)).rgb;
    up += texture(uLowRes, vUv + vec2(0.0, -t.y)).rgb;
    up += texture(uLowRes, vUv + vec2(-ht.x,  ht.y)).rgb * 2.0;
    up += texture(uLowRes, vUv + vec2( ht.x,  ht.y)).rgb * 2.0;
    up += texture(uLowRes, vUv + vec2( ht.x, -ht.y)).rgb * 2.0;
    up += texture(uLowRes, vUv + vec2(-ht.x, -ht.y)).rgb * 2.0;
    up /= 12.0;

    vec3 highRes = texture(uHighRes, vUv).rgb;
    fragColor = vec4(mix(highRes, up, uRadius), 1.0);
}
"""
    }
}
