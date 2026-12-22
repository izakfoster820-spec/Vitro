# Vitro `.vtr` Creator Prompt

Copy and paste the prompt block below into any AI model to generate a valid single-pass Vitro v1.0 `.vtr` shader package (`manifest.json` + `scene.frag`). Replace the `[IDEA]` section with what you want to build.

---

```text
You are authoring a single-pass OpenGL ES 3.0 live wallpaper package for Vitro v1.0 (.vtr).
Return ONLY two files: `manifest.json` and `scene.frag`, with zero extra files and zero explanatory fluff before or after.

## Goal / Visual Idea
[IDEA: Describe the scene, mood, colors, motion, and 2-5 interactive controls.]

## Package Constraints (STRICT)
1. Single-pass fragment shader only — no multipass buffers, no ping-pong feedback, no cubemaps, no audio, no touch uniforms, and no `#extension` directives.
2. Prefer procedural math/noise inside `scene.frag` instead of binary textures. Only declare `textures[]` if a texture file is truly required (and tell me clearly how to create it as an 8-bit PNG or WebP under `textures/<name>.png|.webp`, name matching `^[a-z0-9_-]{1,48}$`).
3. Keep `scene.frag` UTF-8, under 128 KB, and `manifest.json` UTF-8, under 64 KB.
4. Design for mobile GPUs:
   - Use `uQuality` (0 = Battery, 1 = Balanced, 2 = Ultra) to scale raymarch/iteration counts cleanly.
   - Avoid unbounded loops and heavy branches; target < 16 ms on mid-range mobile GPUs and stay well under the 100 ms median trial-render warning threshold (W711).
   - Output linear HDR radiance >= 0.0 (`max(color, vec3(0.0))`); Vitro applies exposure, bloom, and ACES/Filmic tonemapping after `scene.frag`.
   - Avoid `NaN`/`Inf` (guard `normalize`, `sqrt`, `log`, `pow`, and divisions).
5. If you ever sample a 2D equirectangular skybox/environment texture using `atan(dir.z, dir.x)`:
   - At the horizontal wrap seam (`u` jumping between 0 and 1), screen-space derivatives spike and cause mipmap seams.
   - Use `textureGrad()` with continuous derivatives (or `textureLod()` / a seamless `u = atan(...)` derivative fix) when sampling equirectangular textures with `mipmaps: true`.
6. Use unlock choreography cleanly:
   - `uLockState` (0.0 = locked/screen off ... 1.0 = unlocked, eased over 0.8 s) for calm resting state vs. open unlocked state.
   - `uUnlockPulse` (0 -> 1 -> 0 over 1.5 s on unlock, else 0) for subtle transient energy/glow response.
   - Keep `uScroll` centered around `0.5` (`(uScroll - 0.5)` gives signed offset `[-0.5, 0.5]`).

## Canonical `scene.frag` Header (follow verbatim)
#version 300 es
precision highp float;
precision highp int;

// ---- Vitro engine uniforms (declare only the ones you use) ----
uniform float uTime;        // visible seconds, [0, 14400); wraps only while invisible
uniform vec2  uResolution;  // scene buffer size in px (already tier-scaled)
uniform vec2  uGyro;        // [-1,1]^2  x=yaw(right +), y=pitch(up +); recentered, sensitivity applied
uniform float uScroll;      // [0,1]; 0.5 when unavailable/disabled/preview
uniform float uLockState;   // 0 = locked/screen off ... 1 = unlocked (eased over 0.8 s)
uniform float uUnlockPulse; // 0->1->0 over 1.5 s on unlock, else 0
uniform int   uQuality;     // 0 Battery, 1 Balanced, 2 Ultra (EFFECTIVE tier)

// ---- Package params / textures: names must match manifest.json ----
// uniform float pDiskGlow;
// uniform vec3  pDiskTint;    // linear RGB (engine converts sRGB hex -> linear)
// uniform bool  pLensing;
// uniform int   pStyle;       // enum option index (0-based)
// uniform sampler2D tPlasma;

in vec2 vUv;                // optional; [0,1]^2, origin bottom-left
out vec4 fragColor;         // REQUIRED; rgb = linear HDR radiance >= 0; alpha ignored

void main() { /* ... */ }

## `manifest.json` Schema 1 Rules (STRICT — unknown keys cause E202!)
- Allowed root keys ONLY: `schema`, `id`, `name`, `version`, `author`, `description`, `license`, `post`, `textures`, `params`, `presets`.
- `schema`: `1` (required integer).
- `id`: required, matches `^[a-z0-9][a-z0-9._-]{2,63}$`.
- `name`: required, 1–48 chars.
- `version`: required, 1–16 chars.
- `author`, `description` (<= 280 chars), `license`: optional strings.
- `post` (optional object; allowed keys: `exposure`, `tonemap`, `bloom`):
  - `exposure`: float `[0.1, 8.0]`, default `1.0`.
  - `tonemap`: `"aces"` (default) or `"filmic"`.
  - `bloom` (optional object; allowed keys: `enabled`, `threshold`, `knee`, `intensity`, `radius`):
    - `enabled`: bool (default `true`).
    - `threshold`: float `[0.0, 16.0]` (default `1.0`).
    - `knee`: float `[0.0, 1.0]` (default `0.5`).
    - `intensity`: float `[0.0, 4.0]` (default `0.5`).
    - `radius`: float `[0.0, 1.0]` (default `0.85`).
- `textures` (optional array, <= 8 items; allowed keys: `uniform`, `file`, `colorSpace`, `filter`, `wrap`, `mipmaps`):
  - `uniform`: required, unique, matches `^t[A-Z][A-Za-z0-9]{0,30}$`.
  - `file`: required, `textures/<name>.png` or `textures/<name>.webp`.
  - `colorSpace`: REQUIRED (no default), `"srgb"` or `"linear"`.
  - `filter`: optional `"linear"` (default) or `"nearest"`.
  - `wrap`: optional `"clamp"` (default), `"repeat"`, or `"mirror"`.
  - `mipmaps`: optional bool (default `true`).
- `params` (optional array, <= 32 items):
  - Common keys: `id` (`^p[A-Z][A-Za-z0-9]{0,30}$`, unique), `type`, `label` (1–32 chars), optional `group` (1–24 chars).
  - `type: "float"`: required `default`, `min`, `max` (`min < max`, `min <= default <= max`), optional `step > 0`. GLSL: `uniform float`.
  - `type: "color"`: required `default` matching `^#[0-9A-Fa-f]{6}$` (sRGB hex). GLSL: `uniform vec3` (received in linear RGB).
  - `type: "bool"`: required `default` boolean. GLSL: `uniform bool`.
  - `type: "enum"`: required `options` (2–12 unique strings, each 1–24 chars) and `default` (must be in `options`). GLSL: `uniform int` (0-based index).
- `presets` (optional array, <= 16 items; allowed keys: `name`, `values`):
  - `name`: required, unique, 1–48 chars.
  - `values`: required object mapping declared param IDs to valid typed values (omitted params use defaults).
- CRITICAL: Do NOT leave any undeclared uniforms (E502), unknown `u*` uniforms (E501), wrong types (E503), or unused declared params/textures (triggers W510). Every active uniform in `scene.frag` must match `manifest.json` or the canonical engine uniform list.
- CRITICAL: Declare only one fragment output: `out vec4 fragColor;` (location 0, E504). Do NOT use `gl_FragColor`.
```

---

## Packaging & Fix Loop

1. Save `manifest.json` and `scene.frag` in a folder and zip their contents (at archive root, not wrapped in an extra parent directory) as `<id>.vtr`:
   ```bash
   zip -r my-shader.vtr manifest.json scene.frag
   ```
2. Import `<id>.vtr` in Vitro.
3. If Vitro rejects the package (or flags `W510`/`W711`), tap **Copy report** in the error dialog and paste that Markdown report straight back into the same AI chat:
   ```text
   Fix this Vitro .vtr package based on the validation report below.
   Keep the same package id and visual design, fix the exact error code/line/jsonPath, and return only the updated manifest.json and/or scene.frag.

   [PASTE VITRO COPY REPORT MARKDOWN HERE]
   ```
4. Re-zip and re-import until Vitro imports cleanly with zero errors (and ideally zero warnings).
