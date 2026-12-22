package com.izakfoster.vitro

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
import com.izakfoster.vitro.gl.DefaultGlCapsProvider
import com.izakfoster.vitro.gl.FrameStats
import com.izakfoster.vitro.gl.RenderConfig
import com.izakfoster.vitro.gl.RenderThread
import com.izakfoster.vitro.gl.TierProfile
import com.izakfoster.vitro.pkg.model.BloomSpec
import com.izakfoster.vitro.pkg.model.LoadedPackage
import com.izakfoster.vitro.pkg.model.PostSpec
import com.izakfoster.vitro.pkg.model.TonemapMode
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * Debug-only GL harness for verifying RenderThread, HDR bloom, tier switches,
 * pacing, and debug GL error sweeps on physical devices (Strike 1).
 *
 * Lives strictly under `app/src/debug/` so zero harness code enters release builds.
 */
class GlHarnessActivity : ComponentActivity(), SurfaceHolder.Callback2 {

    private lateinit var renderThread: RenderThread
    private lateinit var statsView: TextView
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
