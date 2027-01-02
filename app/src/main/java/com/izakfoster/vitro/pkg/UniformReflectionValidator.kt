package com.izakfoster.vitro.pkg

import com.izakfoster.vitro.pkg.model.ImportError
import com.izakfoster.vitro.pkg.model.ImportWarning
import com.izakfoster.vitro.pkg.model.Manifest
import com.izakfoster.vitro.pkg.model.ParamSpec
import com.izakfoster.vitro.pkg.model.Stage

/**
 * Pure OpenGL ES 3.0 uniform type constants matching `android.opengl.GLES30` values so
 * uniform reflection validation runs cleanly on JVM without Android framework stubs.
 */
object GlTypes {
    const val GL_INT: Int = 0x1404
    const val GL_FLOAT: Int = 0x1406
    const val GL_FLOAT_VEC2: Int = 0x8B50
    const val GL_FLOAT_VEC3: Int = 0x8B51
    const val GL_FLOAT_VEC4: Int = 0x8B52
    const val GL_BOOL: Int = 0x8B56
    const val GL_SAMPLER_2D: Int = 0x8B5E

    fun displayName(glType: Int): String = when (glType) {
        GL_FLOAT -> "float"
        GL_FLOAT_VEC2 -> "vec2"
        GL_FLOAT_VEC3 -> "vec3"
        GL_FLOAT_VEC4 -> "vec4"
        GL_INT -> "int"
        GL_BOOL -> "bool"
        GL_SAMPLER_2D -> "sampler2D"
        else -> "glType(0x${glType.toString(16)})"
    }
}

data class ReflectedUniform(
    val name: String,
    val glType: Int,
    val size: Int = 1,
)

sealed interface ReflectionValidationResult {
    data class Valid(val warnings: List<ImportWarning>) : ReflectionValidationResult
    data class Invalid(val error: ImportError) : ReflectionValidationResult
}

/**
 * Pure active-uniform reflection contract validator (§2.3).
 *
 * - Unknown engine uniform (`u*`) or wrong engine uniform type -> `E501`
 * - Undeclared `p*`/`t*` uniform or unprefixed uniform -> `E502`
 * - Manifest param/texture type mismatch (or unsupported array) -> `E503`
 * - Unused manifest param or texture -> non-blocking `W510` warning
 */
object UniformReflectionValidator {
    val ENGINE_UNIFORM_TYPES: Map<String, Int> = mapOf(
        "uTime" to GlTypes.GL_FLOAT,
        "uResolution" to GlTypes.GL_FLOAT_VEC2,
        "uGyro" to GlTypes.GL_FLOAT_VEC2,
        "uScroll" to GlTypes.GL_FLOAT,
        "uLockState" to GlTypes.GL_FLOAT,
        "uUnlockPulse" to GlTypes.GL_FLOAT,
        "uQuality" to GlTypes.GL_INT,
        "uScreenOnTime" to GlTypes.GL_FLOAT,
        "uPhysics" to GlTypes.GL_FLOAT_VEC2,
    )

    val SLOT_TEXTURE_UNIFORMS: Map<String, Int> = mapOf(
        "uTex0" to 0,
        "uTex1" to 1,
        "uTex2" to 2,
        "uTex3" to 3,
    )

    val SLOT_TEXTURE_SIZE_UNIFORMS: Map<String, Int> = mapOf(
        "uTex0Size" to 0,
        "uTex1Size" to 1,
        "uTex2Size" to 2,
        "uTex3Size" to 3,
    )

    fun validate(
        manifest: Manifest,
        activeUniforms: List<ReflectedUniform>,
        fileName: String = "scene.frag",
    ): ReflectionValidationResult {
        val paramsById = manifest.params.associateBy { it.id }
        val declaredSlots = manifest.textures.mapNotNull { it.slot }.toHashSet()
        val legacyTexturesByUniform = manifest.textures
            .filter { !it.isSlotBased }
            .associateBy { it.resolvedUniform }
        val activeNames = HashSet<String>(activeUniforms.size)

        for (uniform in activeUniforms) {
            val isArray = uniform.size != 1 || uniform.name.endsWith("[0]")
            val baseName = uniform.name.removeSuffix("[0]")
            activeNames.add(baseName)

            when {
                baseName.startsWith("u") -> {
                    val texSlot = SLOT_TEXTURE_UNIFORMS[baseName]
                    val texSizeSlot = SLOT_TEXTURE_SIZE_UNIFORMS[baseName]
                    when {
                        texSlot != null -> {
                            if (isArray || uniform.glType != GlTypes.GL_SAMPLER_2D) {
                                return invalid(
                                    "E501",
                                    "Engine uniform '${uniform.name}' must be sampler2D, found ${GlTypes.displayName(uniform.glType)}.",
                                    fileName,
                                )
                            }
                            if (texSlot !in declaredSlots) {
                                return invalid(
                                    "E502",
                                    "Texture uniform '$baseName' references undeclared texture slot $texSlot in manifest.json.",
                                    fileName,
                                )
                            }
                        }

                        texSizeSlot != null -> {
                            if (isArray || uniform.glType != GlTypes.GL_FLOAT_VEC2) {
                                return invalid(
                                    "E501",
                                    "Engine uniform '${uniform.name}' must be vec2, found ${GlTypes.displayName(uniform.glType)}.",
                                    fileName,
                                )
                            }
                            if (texSizeSlot !in declaredSlots) {
                                return invalid(
                                    "E502",
                                    "Texture size uniform '$baseName' references undeclared texture slot $texSizeSlot in manifest.json.",
                                    fileName,
                                )
                            }
                        }

                        else -> {
                            val expected = ENGINE_UNIFORM_TYPES[baseName]
                                ?: return invalid(
                                    "E501",
                                    "Unknown engine uniform '${uniform.name}'.",
                                    fileName,
                                )
                            if (isArray || uniform.glType != expected) {
                                return invalid(
                                    "E501",
                                    "Engine uniform '${uniform.name}' must be ${GlTypes.displayName(expected)}, found ${GlTypes.displayName(uniform.glType)}.",
                                    fileName,
                                )
                            }
                        }
                    }
                }

                baseName.startsWith("p") -> {
                    val spec = paramsById[baseName]
                        ?: return invalid(
                            "E502",
                            "Uniform '${uniform.name}' is not declared in manifest.json params.",
                            fileName,
                        )
                    val expected = expectedGlType(spec)
                    if (isArray || uniform.glType != expected) {
                        return invalid(
                            "E503",
                            "Parameter uniform '$baseName' must be ${GlTypes.displayName(expected)}, found ${GlTypes.displayName(uniform.glType)}.",
                            fileName,
                        )
                    }
                }

                baseName.startsWith("t") -> {
                    if (!legacyTexturesByUniform.containsKey(baseName)) {
                        return invalid(
                            "E502",
                            "Texture uniform '${uniform.name}' is not declared in manifest.json textures.",
                            fileName,
                        )
                    }
                    if (isArray || uniform.glType != GlTypes.GL_SAMPLER_2D) {
                        return invalid(
                            "E503",
                            "Texture uniform '$baseName' must be sampler2D, found ${GlTypes.displayName(uniform.glType)}.",
                            fileName,
                        )
                    }
                }

                else -> {
                    return invalid(
                        "E502",
                        "Uniform '${uniform.name}' is undeclared and must use a valid u*/p*/t* prefix.",
                        fileName,
                    )
                }
            }
        }

        val warnings = ArrayList<ImportWarning>()
        for (param in manifest.params) {
            if (param.id !in activeNames) {
                warnings.add(
                    ImportWarning(
                        code = "W510",
                        stage = Stage.REFLECT,
                        message = "Declared parameter '${param.id}' is unused in $fileName.",
                        file = fileName,
                    ),
                )
            }
        }
        for (tex in manifest.textures) {
            if (tex.isSlotBased) continue
            val uniformName = tex.resolvedUniform
            if (uniformName !in activeNames) {
                warnings.add(
                    ImportWarning(
                        code = "W510",
                        stage = Stage.REFLECT,
                        message = "Declared texture '$uniformName' is unused in $fileName.",
                        file = fileName,
                    ),
                )
            }
        }

        return ReflectionValidationResult.Valid(warnings)
    }

    private fun expectedGlType(spec: ParamSpec): Int = when (spec) {
        is ParamSpec.FloatParam -> GlTypes.GL_FLOAT
        is ParamSpec.ColorParam -> GlTypes.GL_FLOAT_VEC3
        is ParamSpec.BoolParam -> GlTypes.GL_BOOL
        is ParamSpec.EnumParam -> GlTypes.GL_INT
    }

    private fun invalid(code: String, message: String, fileName: String): ReflectionValidationResult.Invalid =
        ReflectionValidationResult.Invalid(
            ImportError(
                code = code,
                stage = Stage.REFLECT,
                message = message,
                file = fileName,
            ),
        )
}
