package com.izakfoster.vitro.pkg

import com.izakfoster.vitro.gl.TierProfile
import com.izakfoster.vitro.pkg.model.LoadedPackage
import com.izakfoster.vitro.pkg.model.LoadedTexture
import com.izakfoster.vitro.pkg.model.Manifest
import com.izakfoster.vitro.pkg.model.MultiPathPackage
import com.izakfoster.vitro.pkg.model.QualityMode
import com.izakfoster.vitro.pkg.model.RenderPath
import com.izakfoster.vitro.pkg.model.RenderPathId
import com.izakfoster.vitro.pkg.model.SceneQuality
import java.io.File

/**
 * Pure JVM adapter normalizing schema 1 and minimal schema 2 packages into a single
 * schema-agnostic [MultiPathPackage] representation consumed by `SelectionPolicy`.
 */
object PackagePathAdapter {

    fun fromSchema1(loaded: LoadedPackage): MultiPathPackage {
        val defaultPath = RenderPath(
            id = RenderPathId.DEFAULT,
            shaderPath = "scene.frag",
            fragSource = loaded.fragSource,
            qualityMode = QualityMode.TIER_LEGACY,
            defaultSceneQuality = TierProfile.BALANCED.uQuality,
        )
        return MultiPathPackage(
            id = loaded.id,
            paths = mapOf(RenderPathId.DEFAULT to defaultPath),
            textures = loaded.textures,
            post = loaded.post,
        )
    }

    fun fromDirectory(manifest: Manifest, packageDir: File): MultiPathPackage? {
        val loadedTextures = manifest.textures.map { spec ->
            val resolvedFile = TextureBoundsValidator.resolveSafeTextureFile(packageDir, spec.resolvedPath)
                ?: return null
            LoadedTexture(
                spec = spec,
                absolutePath = resolvedFile.absolutePath,
            )
        }

        return when (manifest.schema) {
            ManifestValidator.SCHEMA_V1 -> {
                val fragFile = resolveSafeShaderFile(packageDir, "scene.frag") ?: return null
                val loaded = LoadedPackage(
                    id = manifest.id,
                    fragSource = fragFile.readText(Charsets.UTF_8),
                    textures = loadedTextures,
                    post = manifest.post,
                )
                fromSchema1(loaded)
            }

            ManifestValidator.SCHEMA_V2 -> {
                val pathsSpec = manifest.paths ?: return null
                val highFile = resolveSafeShaderFile(packageDir, pathsSpec.high.shader) ?: return null
                val liteFile = resolveSafeShaderFile(packageDir, pathsSpec.lite.shader) ?: return null
                val pathsMap = linkedMapOf(
                    RenderPathId.HIGH to RenderPath(
                        id = RenderPathId.HIGH,
                        shaderPath = pathsSpec.high.shader,
                        fragSource = highFile.readText(Charsets.UTF_8),
                        qualityMode = QualityMode.PATH_OWNED,
                        defaultSceneQuality = SceneQuality.HIGH,
                    ),
                    RenderPathId.LITE to RenderPath(
                        id = RenderPathId.LITE,
                        shaderPath = pathsSpec.lite.shader,
                        fragSource = liteFile.readText(Charsets.UTF_8),
                        qualityMode = QualityMode.PATH_OWNED,
                        defaultSceneQuality = SceneQuality.LITE,
                    ),
                )
                MultiPathPackage(
                    id = manifest.id,
                    paths = pathsMap,
                    textures = loadedTextures,
                    post = manifest.post,
                )
            }

            else -> null
        }
    }

    fun resolveSafeShaderFile(packageDir: File, relativePath: String): File? {
        if (relativePath.isBlank() ||
            relativePath.indexOf('\u0000') >= 0 ||
            relativePath.startsWith("/") ||
            relativePath.contains('\\')
        ) {
            return null
        }
        val canonicalRoot = packageDir.canonicalFile
        val candidate = File(canonicalRoot, relativePath).canonicalFile
        if (!candidate.path.startsWith(canonicalRoot.path + File.separator)) return null
        return candidate.takeIf { it.isFile }
    }
}
