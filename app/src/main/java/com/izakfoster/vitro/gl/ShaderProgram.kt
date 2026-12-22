package com.izakfoster.vitro.gl

import android.opengl.GLES30

data class UniformInfo(
    val name: String,
    val glType: Int,
    val location: Int,
    val size: Int = 1,
)

enum class ShaderStage {
    VERTEX,
    FRAGMENT,
}

sealed interface ShaderCompileResult {
    data class Success(val program: ShaderProgram) : ShaderCompileResult
    data class CompileError(val stage: ShaderStage, val log: String) : ShaderCompileResult
    data class LinkError(val log: String) : ShaderCompileResult
}

/**
 * Compiled OpenGL ES 3.0 shader program with eager active-uniform reflection (§2.3, Strike 1).
 */
class ShaderProgram private constructor(
    programId: Int,
    private val reflectedUniforms: List<UniformInfo>,
    private val locationByName: Map<String, Int>,
) {
    var programId: Int = programId
        private set

    fun activeUniforms(): List<UniformInfo> = reflectedUniforms

    fun uniformLocation(name: String): Int = locationByName[name] ?: -1

    fun use() {
        if (programId != 0) {
            GLES30.glUseProgram(programId)
        }
    }

    fun setFloat(location: Int, value: Float) {
        if (location >= 0) GLES30.glUniform1f(location, value)
    }

    fun setVec2(location: Int, x: Float, y: Float) {
        if (location >= 0) GLES30.glUniform2f(location, x, y)
    }

    fun setVec3(location: Int, x: Float, y: Float, z: Float) {
        if (location >= 0) GLES30.glUniform3f(location, x, y, z)
    }

    fun setInt(location: Int, value: Int) {
        if (location >= 0) GLES30.glUniform1i(location, value)
    }

    fun setBool(location: Int, value: Boolean) {
        if (location >= 0) GLES30.glUniform1i(location, if (value) 1 else 0)
    }

    fun release() {
        if (programId != 0) {
            GLES30.glDeleteProgram(programId)
            programId = 0
        }
    }

    companion object {
        /**
         * Fixed fullscreen-triangle vertex shader (§2.3, B9).
         * Generates a single oversized triangle via `gl_VertexID` (no VBO) with
         * `vUv` spanning `[0, 1]^2`, origin bottom-left.
         */
        const val FULLSCREEN_TRIANGLE_VERT: String = """#version 300 es
out vec2 vUv;
void main() {
    vec2 pos = vec2(
        float((gl_VertexID & 1) << 2) - 1.0,
        float((gl_VertexID & 2) << 1) - 1.0
    );
    vUv = pos * 0.5 + 0.5;
    gl_Position = vec4(pos, 0.0, 1.0);
}
"""

        fun compile(
            fragmentSource: String,
            vertexSource: String = FULLSCREEN_TRIANGLE_VERT,
        ): ShaderCompileResult {
            val vertShader = compileShader(GLES30.GL_VERTEX_SHADER, vertexSource)
            if (vertShader.error != null) {
                return ShaderCompileResult.CompileError(ShaderStage.VERTEX, vertShader.error)
            }

            val fragShader = compileShader(GLES30.GL_FRAGMENT_SHADER, fragmentSource)
            if (fragShader.error != null) {
                GLES30.glDeleteShader(vertShader.id)
                return ShaderCompileResult.CompileError(ShaderStage.FRAGMENT, fragShader.error)
            }

            val program = GLES30.glCreateProgram()
            if (program == 0) {
                GLES30.glDeleteShader(vertShader.id)
                GLES30.glDeleteShader(fragShader.id)
                return ShaderCompileResult.LinkError("glCreateProgram returned 0")
            }

            GLES30.glAttachShader(program, vertShader.id)
            GLES30.glAttachShader(program, fragShader.id)
            GLES30.glLinkProgram(program)

            // Detach & delete shader objects immediately; program retains linked binary.
            GLES30.glDetachShader(program, vertShader.id)
            GLES30.glDetachShader(program, fragShader.id)
            GLES30.glDeleteShader(vertShader.id)
            GLES30.glDeleteShader(fragShader.id)

            val linkStatus = IntArray(1)
            GLES30.glGetProgramiv(program, GLES30.GL_LINK_STATUS, linkStatus, 0)
            if (linkStatus[0] == 0) {
                val log = GLES30.glGetProgramInfoLog(program)
                GLES30.glDeleteProgram(program)
                return ShaderCompileResult.LinkError(log)
            }

            val uniforms = reflectActiveUniforms(program)
            val locations = HashMap<String, Int>(uniforms.size)
            for (u in uniforms) {
                locations[u.name] = u.location
            }
            return ShaderCompileResult.Success(ShaderProgram(program, uniforms, locations))
        }

        private class CompiledShader(val id: Int, val error: String?)

        private fun compileShader(type: Int, source: String): CompiledShader {
            val shader = GLES30.glCreateShader(type)
            if (shader == 0) {
                return CompiledShader(0, "glCreateShader($type) returned 0")
            }
            GLES30.glShaderSource(shader, source)
            GLES30.glCompileShader(shader)

            val status = IntArray(1)
            GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, status, 0)
            if (status[0] == 0) {
                val log = GLES30.glGetShaderInfoLog(shader)
                GLES30.glDeleteShader(shader)
                return CompiledShader(0, log)
            }
            return CompiledShader(shader, null)
        }

        private fun reflectActiveUniforms(program: Int): List<UniformInfo> {
            val countBuf = IntArray(1)
            val maxLenBuf = IntArray(1)
            GLES30.glGetProgramiv(program, GLES30.GL_ACTIVE_UNIFORMS, countBuf, 0)
            GLES30.glGetProgramiv(program, GLES30.GL_ACTIVE_UNIFORM_MAX_LENGTH, maxLenBuf, 0)

            val count = countBuf[0]
            if (count <= 0) return emptyList()
            val maxLen = maxLenBuf[0].coerceAtLeast(1)

            val lengthBuf = IntArray(1)
            val sizeBuf = IntArray(1)
            val typeBuf = IntArray(1)
            val nameBuf = ByteArray(maxLen)

            val result = ArrayList<UniformInfo>(count)
            for (i in 0 until count) {
                GLES30.glGetActiveUniform(
                    program,
                    i,
                    maxLen,
                    lengthBuf,
                    0,
                    sizeBuf,
                    0,
                    typeBuf,
                    0,
                    nameBuf,
                    0,
                )
                val len = lengthBuf[0].coerceIn(0, maxLen)
                val name = String(nameBuf, 0, len, Charsets.UTF_8)
                val location = GLES30.glGetUniformLocation(program, name)
                result.add(
                    UniformInfo(
                        name = name,
                        glType = typeBuf[0],
                        location = location,
                        size = sizeBuf[0],
                    ),
                )
            }
            return result
        }
    }
}
