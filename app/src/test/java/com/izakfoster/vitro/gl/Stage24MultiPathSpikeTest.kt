package com.izakfoster.vitro.gl

import com.izakfoster.vitro.pkg.ArchiveExtractResult
import com.izakfoster.vitro.pkg.ManifestValidationResult
import com.izakfoster.vitro.pkg.ManifestValidator
import com.izakfoster.vitro.pkg.PackagePathAdapter
import com.izakfoster.vitro.pkg.ShaderSourceRules
import com.izakfoster.vitro.pkg.SourceValidationResult
import com.izakfoster.vitro.pkg.VtrArchiveReader
import com.izakfoster.vitro.pkg.VtrFixtureBuilder
import com.izakfoster.vitro.pkg.model.RenderPathId
import com.izakfoster.vitro.pkg.model.SceneQuality
import com.izakfoster.vitro.signals.ThermalLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * End-to-end JVM Spike demonstrating all Stage 2.4 requirements:
 * 1. A schema 2 `.vtr` package contains High and Lite paths.
 * 2. Both paths extract and validate cleanly.
 * 3. Schema 1 legacy packages (`event-horizon`, `aether-bloom`) adapt into a single-path model.
 * 4. `SelectionPolicy` resolves High under suitable config and Lite under constrained config.
 * 5. Both schema 2 paths and adapted schema 1 packages flow through the exact same
 *    `ResolvedRenderConfig` / `Renderer.planFrame` contract with zero schema knowledge in `Renderer`.
 */
class Stage24MultiPathSpikeTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun schema2HighAndLiteAndAdaptedSchema1ShareSameRendererContract() {
        // 1 & 2. Build and validate schema 2 .vtr archive with High and Lite shaders.
        val s2Zip = VtrFixtureBuilder.buildCustomZip(
            File(tempFolder.newFolder("spike_s2"), "schema2-spike.vtr"),
            linkedMapOf(
                "manifest.json" to VtrFixtureBuilder.readFixtureResourceText("schema2_spike", "manifest.json").toByteArray(Charsets.UTF_8),
                "paths/high.frag" to VtrFixtureBuilder.readFixtureResourceText("schema2_spike", "paths/high.frag").toByteArray(Charsets.UTF_8),
                "paths/lite.frag" to VtrFixtureBuilder.readFixtureResourceText("schema2_spike", "paths/lite.frag").toByteArray(Charsets.UTF_8),
            ),
        )
        val s2Dir = tempFolder.newFolder("spike_s2_dir")
        val s2Extracted = VtrArchiveReader.extract(s2Zip, s2Dir) as ArchiveExtractResult.Success
        val s2Manifest = (ManifestValidator.validate(File(s2Dir, "manifest.json").readBytes(), s2Extracted.extractedFiles)
            as ManifestValidationResult.Valid).manifest
        assertTrue(ShaderSourceRules.validate(File(s2Dir, "paths/high.frag").readBytes(), "paths/high.frag") is SourceValidationResult.Valid)
        assertTrue(ShaderSourceRules.validate(File(s2Dir, "paths/lite.frag").readBytes(), "paths/lite.frag") is SourceValidationResult.Valid)

        val schema2Multi = PackagePathAdapter.fromDirectory(s2Manifest, s2Dir)
        assertNotNull(schema2Multi)

        // 3. Adapt untouched real schema 1 packages.
        val aetherDir = extractRepoSample("samples/aether-bloom/aether-bloom.vtr", "spike_aether")
        val aetherManifest = (ManifestValidator.validate(File(aetherDir, "manifest.json").readBytes())
            as ManifestValidationResult.Valid).manifest
        val aetherMulti = PackagePathAdapter.fromDirectory(aetherManifest, aetherDir)!!

        val horizonDir = extractRepoSample("samples/event-horizon/event-horizon.vtr", "spike_horizon")
        val horizonManifest = (ManifestValidator.validate(File(horizonDir, "manifest.json").readBytes())
            as ManifestValidationResult.Valid).manifest
        val horizonMulti = PackagePathAdapter.fromDirectory(horizonManifest, horizonDir)!!

        // 4 & 5. Resolve High vs Lite for schema 2 and default path for adapted schema 1.
        val highConfig = (SelectionPolicy.resolve(
            SelectionInput(
                pkg = schema2Multi!!,
                selectedTier = TierProfile.ULTRA,
                preferredPath = PathPreference.AUTO,
            ),
        ) as SelectionResult.Resolved).config

        val liteConfig = (SelectionPolicy.resolve(
            SelectionInput(
                pkg = schema2Multi,
                selectedTier = TierProfile.BALANCED,
                preferredPath = PathPreference.HIGH,
                runtimeHealth = RuntimeHealth(thermalLevel = ThermalLevel.MODERATE),
                policyFlags = PolicyFlags(autoBattery = false, autoAdaptive = true),
            ),
        ) as SelectionResult.Resolved).config

        val aetherBatteryConfig = (SelectionPolicy.resolve(
            SelectionInput(
                pkg = aetherMulti,
                selectedTier = TierProfile.BATTERY,
                preferredPath = PathPreference.AUTO,
            ),
        ) as SelectionResult.Resolved).config

        val horizonBalancedConfig = (SelectionPolicy.resolve(
            SelectionInput(
                pkg = horizonMulti,
                selectedTier = TierProfile.BALANCED,
                preferredPath = PathPreference.AUTO,
            ),
        ) as SelectionResult.Resolved).config

        // 6 & 7. Feed every resolved configuration through the identical Renderer frame-plan contract.
        val highPlan = Renderer.planFrame(1080, 2400, highConfig)
        val litePlan = Renderer.planFrame(1080, 2400, liteConfig)
        val aetherPlan = Renderer.planFrame(1080, 2400, aetherBatteryConfig)
        val horizonPlan = Renderer.planFrame(1080, 2400, horizonBalancedConfig)

        assertEquals(RenderPathId.HIGH, highConfig.selectedPath)
        assertEquals(SizePx(1080, 2400), highPlan.sceneSize)
        assertEquals(6, highPlan.bloomMipSizes.size)
        assertEquals(60, highPlan.fpsCap)
        assertEquals(SceneQuality.HIGH, highPlan.sceneQuality)

        assertEquals(RenderPathId.LITE, liteConfig.selectedPath)
        assertEquals(SizePx(594, 1320), litePlan.sceneSize)
        assertEquals(3, litePlan.bloomMipSizes.size)
        assertEquals(30, litePlan.fpsCap)
        assertEquals(SceneQuality.LITE, litePlan.sceneQuality)
        assertNotEquals(highPlan.fragSource, litePlan.fragSource)

        assertEquals(RenderPathId.DEFAULT, aetherBatteryConfig.selectedPath)
        assertEquals(SizePx(594, 1320), aetherPlan.sceneSize)
        assertEquals(TierProfile.BATTERY.uQuality, aetherPlan.sceneQuality)

        assertEquals(RenderPathId.DEFAULT, horizonBalancedConfig.selectedPath)
        assertEquals(SizePx(810, 1800), horizonPlan.sceneSize)
        assertEquals(TierProfile.BALANCED.uQuality, horizonPlan.sceneQuality)

        // Confirm schema 2 shaders have no legacy pDetail + (uQuality - 1) double degradation.
        assertTrue(!highPlan.fragSource.contains("uQuality"))
        assertTrue(!litePlan.fragSource.contains("uQuality"))
    }

    private fun extractRepoSample(relativePath: String, folderName: String): File {
        val sampleFile = listOf(
            File("../$relativePath"),
            File(relativePath),
        ).firstOrNull { it.isFile }
        assertNotNull("Expected $relativePath to exist", sampleFile)
        val outDir = tempFolder.newFolder(folderName)
        val extracted = VtrArchiveReader.extract(sampleFile!!, outDir)
        assertTrue("Expected extraction success for $relativePath, got $extracted", extracted is ArchiveExtractResult.Success)
        return outDir
    }
}
