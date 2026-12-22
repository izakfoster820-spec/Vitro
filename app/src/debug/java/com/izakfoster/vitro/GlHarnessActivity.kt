package com.izakfoster.vitro

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Intent
import android.app.WallpaperManager
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.os.Bundle
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.izakfoster.vitro.core.VitroPaths
import com.izakfoster.vitro.data.ActiveConfig
import com.izakfoster.vitro.data.ActiveConfigStore
import com.izakfoster.vitro.data.WallpaperStatusStore
import com.izakfoster.vitro.gl.DefaultGlCapsProvider
import com.izakfoster.vitro.gl.FrameStats
import com.izakfoster.vitro.gl.RenderConfig
import com.izakfoster.vitro.gl.RenderThread
import com.izakfoster.vitro.gl.TierProfile
import com.izakfoster.vitro.pkg.PackageStore
import com.izakfoster.vitro.pkg.model.BloomSpec
import com.izakfoster.vitro.pkg.model.LoadedPackage
import com.izakfoster.vitro.pkg.model.PostSpec
import com.izakfoster.vitro.pkg.model.TonemapMode
import com.izakfoster.vitro.wallpaper.VitroWallpaperService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import java.util.UUID

/**
 * Debug-only GL harness for verifying RenderThread, HDR bloom, tier switches,
 * pacing, live wallpaper picker launch, and debug GL error sweeps on physical devices (Strikes 1 & 3B).
 *
 * Lives strictly under `app/src/debug/` so zero harness code enters release builds.
 */
@SuppressLint("SetTextI18n")
class GlHarnessActivity : ComponentActivity(), SurfaceHolder.Callback2 {

    private lateinit var renderThread: RenderThread
    private lateinit var statsView: TextView
    private lateinit var wallpaperStatusView: TextView
    private val tierButtons = LinkedHashMap<TierProfile, Button>()

    private var currentTier: TierProfile = TierProfile.BALANCED
    private var surfaceAttached: Boolean = false

    private val harnessPackage = LoadedPackage(
        id = "debug-hdr-harness",
        fragSource = HARNESS_HDR_SHADER,
        post = PostSpec(
            exposure = 1.0f,
            tonemap = TonemapMode.ACES,
            bloom = BloomSpec(
                enabled = true,
                threshold = 1.0f,
                knee = 0.5f,
                intensity = 0.65f,
                radius = 0.85f,
            ),
        ),
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        renderThread = RenderThread("VitroGlHarness", DefaultGlCapsProvider)
        applyTier(currentTier)

        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }

        val surfaceView = SurfaceView(this).apply {
            holder.setFormat(PixelFormat.RGBX_8888)
            holder.addCallback(this@GlHarnessActivity)
        }
        root.addView(
            surfaceView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )

        val overlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 32, 32, 32)
        }

        statsView = TextView(this).apply {
            setTextColor(Color.WHITE)
            setBackgroundColor(0x9909090B.toInt())
            typeface = Typeface.MONOSPACE
            textSize = 12f
            setPadding(24, 18, 24, 18)
        }
        overlay.addView(
            statsView,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )

        val buttonRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 16, 0, 0)
        }

        for (tier in TierProfile.entries) {
            val btn = Button(this).apply {
                text = tier.name
                isAllCaps = false
                setOnClickListener { applyTier(tier) }
            }
            tierButtons[tier] = btn
            buttonRow.addView(
                btn,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
            )
        }
        overlay.addView(
            buttonRow,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )

        val wallpaperRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 8, 0, 0)
        }
        val installReloadBtn = Button(this).apply {
            text = "Install hello-vitro & Reload"
            isAllCaps = false
            setOnClickListener { installHelloVitroAndReload() }
        }
        val pickerBtn = Button(this).apply {
            text = "Open Live Wallpaper Picker"
            isAllCaps = false
            setOnClickListener { openLiveWallpaperPicker() }
        }
        wallpaperRow.addView(
            installReloadBtn,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        wallpaperRow.addView(
            pickerBtn,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        overlay.addView(
            wallpaperRow,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )

        wallpaperStatusView = TextView(this).apply {
            setTextColor(0xFFE4E4E7.toInt())
            setBackgroundColor(0x9909090B.toInt())
            typeface = Typeface.MONOSPACE
            textSize = 11f
            setPadding(24, 12, 24, 12)
            text = "Wallpaper: ready"
        }
        overlay.addView(
            wallpaperStatusView,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = 8
            },
        )

        root.addView(
            overlay,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP,
            ),
        )

        ViewCompat.setOnApplyWindowInsetsListener(overlay) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(32 + bars.left, 32 + bars.top, 32 + bars.right, 32 + bars.bottom)
            insets
        }

        setContentView(root)
        updateTierButtonStates()

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                renderThread.stats.collect { stats ->
                    renderStats(stats)
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        renderThread.setGate(true)
    }

    override fun onPause() {
        renderThread.setGate(false)
        super.onPause()
    }

    override fun onDestroy() {
        renderThread.release()
        super.onDestroy()
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        // Wait for surfaceChanged with valid dimensions before attaching.
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        if (!surfaceAttached) {
            surfaceAttached = true
            renderThread.attachSurface(holder.surface, width, height)
        } else {
            renderThread.resize(width, height)
        }
    }

    override fun surfaceRedrawNeeded(holder: SurfaceHolder) {
        renderThread.drawFrameBlocking(250L)
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        surfaceAttached = false
        renderThread.detachSurfaceBlocking(1000L)
    }

    private fun applyTier(tier: TierProfile) {
        currentTier = tier
        renderThread.applyConfig(
            RenderConfig(
                loadedPackage = harnessPackage,
                effectiveTier = tier,
            ),
        )
        updateTierButtonStates()
    }

    private fun installHelloVitroAndReload() {
        lifecycleScope.launch {
            val resultText = withContext(Dispatchers.IO) {
                runCatching {
                    val paths = VitroPaths(filesDir, cacheDir)
                    val packageStore = PackageStore(paths)
                    val stagingDir = paths.stagingDir(UUID.randomUUID().toString())
                    try {
                        stagingDir.mkdirs()
                        File(stagingDir, "manifest.json").writeText(DEBUG_HELLO_MANIFEST, Charsets.UTF_8)
                        File(stagingDir, "scene.frag").writeText(HARNESS_HDR_SHADER, Charsets.UTF_8)
                        packageStore.installFromStaging(
                            stagingDir = stagingDir,
                            id = DEBUG_HELLO_PACKAGE_ID,
                            replaceExisting = true,
                        )
                    } catch (t: Throwable) {
                        stagingDir.deleteRecursively()
                        throw t
                    }
                    val activeStore = ActiveConfigStore.withBroadcast(this@GlHarnessActivity, paths)
                    val written = activeStore.write(ActiveConfig(packageId = DEBUG_HELLO_PACKAGE_ID))
                    val status = WallpaperStatusStore(paths).read()
                    val statusSummary = if (status == null) {
                        "pending"
                    } else {
                        "${status.state.name} rev=${status.appliedRevision} pkg=${status.packageId}"
                    }
                    "Installed $DEBUG_HELLO_PACKAGE_ID | wrote rev=${written.revision} | status=$statusSummary"
                }.getOrElse { t ->
                    "Install/reload failed: ${t.message ?: t::class.java.simpleName}"
                }
            }
            wallpaperStatusView.text = resultText
        }
    }

    private fun openLiveWallpaperPicker() {
        val component = ComponentName(this, VitroWallpaperService::class.java)
        val directIntent = Intent(WallpaperManager.ACTION_CHANGE_LIVE_WALLPAPER)
            .putExtra(WallpaperManager.EXTRA_LIVE_WALLPAPER_COMPONENT, component)
        try {
            startActivity(directIntent)
        } catch (_: ActivityNotFoundException) {
            runCatching {
                startActivity(Intent(WallpaperManager.ACTION_LIVE_WALLPAPER_CHOOSER))
            }.onFailure { t ->
                wallpaperStatusView.text = "Wallpaper picker unavailable: ${t.message ?: t::class.java.simpleName}"
            }
        }
    }

    private fun updateTierButtonStates() {
        for ((tier, button) in tierButtons) {
            button.isEnabled = tier != currentTier
        }
    }

    private fun renderStats(stats: FrameStats) {
        statsView.text = String.format(
            Locale.US,
            "State: %s | Tier: %s (passes=%d)\n" +
                "FPS: %.1f | Frame: %.2f ms | Scene: %dx%d\n" +
                "HDR: %s | CtxGen: %d | Compiles: %d | GlErr: %d\n" +
                "GPU: %s",
            stats.state.name,
            stats.tier.name,
            stats.tier.totalBloomPasses,
            stats.fps,
            stats.frameMs,
            stats.sceneWidth,
            stats.sceneHeight,
            stats.hdrFormat.label,
            stats.contextGeneration,
            stats.programCompileCount,
            stats.glErrorCount,
            stats.glRenderer,
        )
    }

    companion object {
        private const val DEBUG_HELLO_PACKAGE_ID = "hello-vitro"
        private const val DEBUG_HELLO_MANIFEST = """{
  "schema": 1,
  "id": "hello-vitro",
  "name": "Hello Vitro (Debug)",
  "version": "1.0.0",
  "post": {
    "exposure": 1.0,
    "tonemap": "aces",
    "bloom": {
      "enabled": true,
      "threshold": 1.0,
      "knee": 0.5,
      "intensity": 0.65,
      "radius": 0.85
    }
  }
}"""
        private const val HARNESS_HDR_SHADER: String = """#version 300 es
precision highp float;
precision highp int;

uniform float uTime;
uniform vec2 uResolution;
uniform int uQuality;

in vec2 vUv;
out vec4 fragColor;

void main() {
    vec2 p = (vUv - 0.5) * vec2(uResolution.x / max(uResolution.y, 1.0), 1.0);
    float r = length(p);
    float a = atan(p.y, p.x);

    // Subtle dark obsidian backdrop with HDR glowing orbital ring (> 1.0 radiance for bloom)
    vec3 bg = mix(vec3(0.008, 0.010, 0.016), vec3(0.025, 0.028, 0.045), smoothstep(0.9, 0.0, r));

    float ringRadius = 0.24 + 0.025 * sin(a * 3.0 + uTime * 1.2);
    float ringDist = abs(r - ringRadius);
    float core = exp(-ringDist * 48.0) * (2.6 + 1.1 * sin(a * 2.0 - uTime * 2.1));
    float halo = exp(-ringDist * 10.0) * 0.45;

    vec3 warm = vec3(1.0, 0.55, 0.22);
    vec3 cool = vec3(0.28, 0.62, 1.0);
    vec3 tint = mix(warm, cool, 0.5 + 0.5 * sin(a + uTime * 0.7));

    // Quality-dependent subtle orbital spark count
    int sparks = (uQuality == 0) ? 2 : ((uQuality == 1) ? 4 : 6);
    vec3 sparkGlow = vec3(0.0);
    for (int i = 0; i < sparks; i++) {
        float fi = float(i);
        float ang = uTime * (0.6 + fi * 0.17) + fi * 1.0472;
        vec2 sp = vec2(cos(ang), sin(ang)) * (0.24 + 0.06 * sin(uTime + fi));
        float d = length(p - sp);
        sparkGlow += mix(cool, warm, fract(fi * 0.37)) * exp(-d * 34.0) * 3.2;
    }

    fragColor = vec4(bg + tint * (core + halo) + sparkGlow, 1.0);
}
"""
    }
}
