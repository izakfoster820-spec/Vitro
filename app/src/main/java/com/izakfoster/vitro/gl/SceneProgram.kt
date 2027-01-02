package com.izakfoster.vitro.gl

import android.opengl.GLES30
import com.izakfoster.vitro.BuildConfig
import com.izakfoster.vitro.core.Clock
import com.izakfoster.vitro.core.SystemClock
import com.izakfoster.vitro.debug.CompileTraceContext
import com.izakfoster.vitro.debug.Stage23bExperimentLogger
import com.izakfoster.vitro.pkg.model.ParamValue
import com.izakfoster.vitro.signals.UniformInputs

/**
 * Wraps a compiled package `scene.frag` [ShaderProgram] with cached locations for all
 * engine uniforms (`u*`), package params (`p*`), and texture samplers (`t*`) (§2.3, §3.5).
 */
class SceneProgram private constructor(
    val program: ShaderProgram,
) {
    private val uTime = program.uniformLocation("uTime")
    private val uResolution = program.uniformLocation("uResolution")
    private val uGyro = program.uniformLocation("uGyro")
    private val uScroll = program.uniformLocation("uScroll")
    private val uLockState = program.uniformLocation("uLockState")
    private val uUnlockPulse = program.uniformLocation("uUnlockPulse")
    private val uQuality = program.uniformLocation("uQuality")
    private val uScreenOnTime = program.uniformLocation("uScreenOnTime")
    private val uPhysics = program.uniformLocation("uPhysics")
    private val uTexLocs = IntArray(4) { i -> program.uniformLocation("uTex$i") }
    private val uTexSizeLocs = IntArray(4) { i -> program.uniformLocation("uTex${i}Size") }
    private val boundSlotsScratch = BooleanArray(4)

    fun activeUniforms(): List<UniformInfo> = program.activeUniforms()

    fun bind(
        timeSec: Float,
        sceneWidth: Int,
        sceneHeight: Int,
        inputs: UniformInputs,
        quality: Int,
        paramValues: Map<String, ParamValue>,
        textures: List<UploadedTexture>,
    ) {
        program.use()
        program.setFloat(uTime, timeSec)
        program.setVec2(uResolution, sceneWidth.toFloat(), sceneHeight.toFloat())
        program.setVec2(uGyro, inputs.gyroX, inputs.gyroY)
        program.setFloat(uScroll, inputs.scroll)
        program.setFloat(uLockState, inputs.lockState)
        program.setFloat(uUnlockPulse, inputs.unlockPulse)
        program.setInt(uQuality, quality)
        program.setFloat(uScreenOnTime, inputs.screenOnTime)
        program.setVec2(uPhysics, inputs.physicsX, inputs.physicsY)

        for ((name, value) in paramValues) {
            val loc = program.uniformLocation(name)
            if (loc < 0) continue
            when (value) {
                is ParamValue.FloatValue -> program.setFloat(loc, value.value)
                is ParamValue.ColorValue -> program.setVec3(loc, value.r, value.g, value.b)
                is ParamValue.BoolValue -> program.setBool(loc, value.value)
                is ParamValue.EnumValue -> program.setInt(loc, value.index)
            }
        }

        boundSlotsScratch.fill(false)
        for (unit in textures.indices) {
            val tex = textures[unit]
            val slot = tex.slot
            if (slot != null && slot in 0..3) {
                boundSlotsScratch[slot] = true
                val texLoc = uTexLocs[slot]
                if (texLoc >= 0) {
                    GLES30.glActiveTexture(GLES30.GL_TEXTURE0 + slot)
                    GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex.textureId)
                    program.setInt(texLoc, slot)
                }
                val sizeLoc = uTexSizeLocs[slot]
                if (sizeLoc >= 0) {
                    program.setVec2(sizeLoc, tex.width.toFloat(), tex.height.toFloat())
                }
            } else {
                val loc = program.uniformLocation(tex.uniform)
                if (loc < 0) continue
                GLES30.glActiveTexture(GLES30.GL_TEXTURE0 + unit)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex.textureId)
                program.setInt(loc, unit)
            }
        }
        for (slot in 0..3) {
            if (!boundSlotsScratch[slot]) {
                val sizeLoc = uTexSizeLocs[slot]
                if (sizeLoc >= 0) {
                    program.setVec2(sizeLoc, 0f, 0f)
                }
            }
        }
    }

    fun release() {
        program.release()
    }

    companion object {
        fun fromProgram(program: ShaderProgram): SceneProgram = SceneProgram(program)

        fun compile(
            fragSource: String,
            compileContext: CompileTraceContext? = null,
            clock: Clock = SystemClock,
        ): Result {
            val traceContext = if (BuildConfig.DEBUG) {
                compileContext ?: Stage23bExperimentLogger.untrackedCompileContext()
            } else {
                null
            }
            val startMonoNanos = if (traceContext != null) {
                Stage23bExperimentLogger.logCompileStart(traceContext, clock = clock)
            } else {
                0L
            }
            val result = try {
                when (val compiled = ShaderProgram.compile(fragSource)) {
                    is ShaderCompileResult.Success -> Result.Success(SceneProgram(compiled.program))
                    is ShaderCompileResult.CompileError -> Result.Error(
                        stage = compiled.stage.name,
                        log = compiled.log,
                    )
                    is ShaderCompileResult.LinkError -> Result.Error(
                        stage = "LINK",
                        log = compiled.log,
                    )
                }
            } catch (t: Throwable) {
                if (traceContext != null) {
                    Stage23bExperimentLogger.logCompileEnd(
                        ctx = traceContext,
                        startMonoNanos = startMonoNanos,
                        success = false,
                        errorStage = t::class.java.simpleName,
                        clock = clock,
                    )
                }
                throw t
            }
            if (traceContext != null) {
                when (result) {
                    is Result.Success -> Stage23bExperimentLogger.logCompileEnd(
                        ctx = traceContext,
                        startMonoNanos = startMonoNanos,
                        success = true,
                        clock = clock,
                    )
                    is Result.Error -> Stage23bExperimentLogger.logCompileEnd(
                        ctx = traceContext,
                        startMonoNanos = startMonoNanos,
                        success = false,
                        errorStage = result.stage,
                        clock = clock,
                    )
                }
            }
            return result
        }
    }

    sealed interface Result {
        data class Success(val sceneProgram: SceneProgram) : Result
        data class Error(val stage: String, val log: String) : Result
    }
}
