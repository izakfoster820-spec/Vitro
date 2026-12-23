# Vitro `.vtr` Creation Playbook

Battle-tested engineering & craft guide for authoring cinema-grade, 60 FPS, zero-error single-pass **GLSL ES 3.00** live wallpaper packages (`.vtr`, Schema 1) for **Vitro v1.1** (100% backward compatible with v1.0.0).

> **Copy-paste starter:** Feed this file plus `docs/VTR_SPEC.md` and `samples/event-horizon/` to any AI model along with your visual idea, and require it to follow all 7 sections and pass the self-audit checklist before packing `<id>.vtr`.

---

## 1. Role & Golden Reference

- **Formal contract:** [`docs/VTR_SPEC.md`](docs/VTR_SPEC.md) — authoritative Schema 1 rules, reflection semantics, and `E1xx–E7xx` / `W510` / `W711` codes.
- **Craft & performance playbook:** This file (`CREATOR_PROMPT.md`) — real-hardware rules verified on `Xiaomi Pad 8 / Adreno 825 / HyperOS`.
- **Gold-standard reference implementation:** [`samples/event-horizon/`](samples/event-horizon/) (`v1.2.0`) — single-pass 3D Schwarzschild black hole (`scene.frag` ~15 KB, `.vtr` ~6.4 KB, 0 textures, 38/52/68 adaptive steps, exact equatorial plane crossings, cinematic unlock sweep). Use [`samples/hello-vitro/`](samples/hello-vitro/) only for a minimal skeleton.
- **Empty-APK policy (STRICT):** Store source files and packed `.vtr` archives strictly under `samples/<id>/`. **Never** place `.vtr` files inside `app/src/main/assets/` or anywhere under `app/` — Vitro APKs must contain `0` bundled `.vtr` packages.
- **Engine boundaries:** Single-pass fragment shader only. No multi-pass/ping-pong buffers, no cubemaps, no audio, no touch uniforms, no `#extension` directives, no custom physics or dynamic code execution.

---

## 2. Mandatory Engine & Validator Compliance Checklist (Zero `E1xx–E7xx` / `W510` / `W711`)

### Canonical `scene.frag` Header (follow verbatim)

```glsl
#version 300 es
precision highp float;
precision highp int;

// ---- Vitro engine uniforms (declare only the ones you use) ----
uniform float uTime;         // visible seconds, [0, 14400); wraps only while invisible
uniform float uScreenOnTime; // seconds since wake (resets on ACTION_SCREEN_ON / visible after off), [0, 3600]
uniform vec2  uResolution;   // scene buffer size in px (already tier-scaled)
uniform vec2  uGyro;         // [-1,1]^2  x=yaw(right +), y=pitch(up +); recentered, sensitivity applied
uniform vec2  uPhysics;      // [-1,1]^2  slightly overdamped CPU spring-damper driven by gyro velocity
uniform float uScroll;       // [0,1]; 0.5 when unavailable/disabled/preview
uniform float uLockState;    // 0 = locked/screen off ... 1 = unlocked (eased over 0.8 s)
uniform float uUnlockPulse;  // 0->1->0 over 1.5 s (peak at 0.3 s) on unlock, else 0
uniform int   uQuality;      // 0 Battery, 1 Balanced, 2 Ultra (EFFECTIVE tier)

// ---- Optional v1.1 slot textures (declare only slots listed in manifest.json; never triggers W510) ----
// uniform sampler2D uTex0;     // slots 0..3
// uniform vec2      uTex0Size; // pixel size (w, h); (0, 0) when unbound

// ---- Package params / legacy v1.0 textures: exact match with manifest.json ----
// uniform float pMass;
// uniform vec3  pCoreColor;     // linear RGB (engine converts sRGB hex -> linear)
// uniform bool  pUnlockSweep;   // uploaded via glUniform1i
// uniform int   pPalette;       // 0-based enum option index
// uniform sampler2D tPlasma;    // legacy v1.0 mode only

in vec2 vUv;                 // optional; [0,1]^2, origin bottom-left
out vec4 fragColor;          // REQUIRED; single output at location 0; rgb = linear HDR >= 0

void main() { /* ... */ }
```

### Strict GLSL ES 3.00 Hygiene (`E301–E304`, `E401–E402`, `E501–E504`, `W510`)

- First non-empty line **must** be exactly `#version 300 es` (`E301`). No duplicate `#version` (`E302`). Zero `#extension` directives (`E303`). Valid UTF-8, `<= 128 KB` (`E304`).
- **Pure ASCII only** in GLSL (no Unicode dashes, arrows, Greek letters, or smart quotes in code or comments).
- **Strict float literals everywhere:** always write `1.0`, `0.0`, `2.0` — never bare ints where floats are expected.
- **Zero `NaN` / `Inf` pixels:** guard every denominator (`max(r, 1e-4)`), `pow(max(x, 0.0), y)`, `sqrt(max(x, 0.0))`, `log(max(x, 1e-4))`, and `safeNorm(v)` (`float l2 = dot(v, v); return l2 > 1e-10 ? v * inversesqrt(l2) : vec3(0.0, 0.0, 1.0);`).
- **Safe HDR output:** clamp non-negative linear radiance softly below `RGBA16F` half-float overflow: `fragColor = vec4(clamp(max(color, vec3(0.0)), vec3(0.0), vec3(24.0)), 1.0);` (alpha is ignored by Vitro, always output `1.0`).
- **Forbidden legacy tokens:** no `gl_FragColor`, no `texture2D`, no undeclared uniforms or unprefixed uniforms (`E502`), no unknown `u*` or wrong engine uniform types (`E501`).
- **Single output:** declare **exactly one** `out vec4 fragColor;` bound to location 0 (`E504`).
- **Zero dead uniforms (`W510`):** every `p*` param (and legacy `t*` texture) declared in `manifest.json` **must** be actively referenced in `scene.frag`'s live output math so the GLSL compiler optimizer never strips it during `glGetActiveUniform` reflection. **v1.1 slot textures (`uTex0`..`uTex3`, `uTex0Size`..`uTex3Size`) are optional in shaders and never trigger `W510`.**

### Strict `manifest.json` Schema 1 Rules (`E200–E209`)

Unknown keys in **any** object are rejected immediately (`ignoreUnknownKeys = false` -> `E202`).

| Scope | Allowed Keys & Exact Limits (from `ManifestValidator.kt`) |
|---|---|
| Archive (`E101–E108`) | ZIP (deflate/store), `<= 64 MB` staged, `<= 128 MB` uncompressed, `<= 48` entries, `<= 200:1` ratio per entry. Root whitelist only: `manifest.json` (req), `scene.frag` (req), `preview.webp` (opt), `(assets\|textures)/<name>.png\|.webp` (`[a-z0-9_-]{1,48}`, opt). |
| Root (`E201–E204`) | `schema` (`1`, req int), `id` (`^[a-z0-9][a-z0-9._-]{2,63}$`, req), `name` (1–48 chars, req), `version` (1–16 chars, req), `author` (opt), `description` (`<= 280` chars, opt), `license` (opt), `post`, `textures`, `params`, `presets`. Size `<= 64 KB` UTF-8. |
| `post` (`E205`) | `exposure` `[0.1, 8.0]` (def `1.0`), `tonemap` `"aces"` (def) or `"filmic"`, `bloom`: `{ enabled (bool, def true), threshold [0.0, 16.0] (def 1.0), knee [0.0, 1.0] (def 0.5), intensity [0.0, 4.0] (def 0.5), radius [0.0, 1.0] (def 0.85) }`. |
| `textures[]` v1.1 slot (`E209`) | `<= 4` items; 8-bit PNG/WebP only; `<= min(2048, GL_MAX_TEXTURE_SIZE)` (`E601`); `<= 16 MB` file / `<= 64 MB` total decoded (`E602`). Keys: `slot` (`0..3`, unique int, req), `path` (`^(assets\|textures)/[a-z0-9_-]{1,48}\.(png\|webp)$`, req), `filter` (`"linear"` def \| `"nearest"`), `wrap` (`"clamp"` def \| `"repeat"` \| `"mirror"`), `colorSpace` (`"srgb"` def \| `"linear"`), `mipmaps` (bool, def `false`). Bound as `uTex0..uTex3` + `uTex0Size..uTex3Size`. |
| `textures[]` v1.0 legacy (`E209`) | Backward-compatible, `<= 8` items (do not mix with slot mode). Keys: `uniform` (`^t[A-Z][A-Za-z0-9]{0,30}$`, unique), `file` (`^textures/[a-z0-9_-]{1,48}\.(png\|webp)$`), `colorSpace` (req: `"srgb"` \| `"linear"`), `filter`, `wrap`, `mipmaps` (def `true`). |
| `params[]` (`E206–E207`) | `<= 32` items. Common keys: `id` (`^p[A-Z][A-Za-z0-9]{0,30}$`, unique), `type`, `label` (1–32 chars), `group` (opt, 1–24 chars). `float`: `min < max`, `min <= default <= max`, opt `step > 0`. `color`: `^#[0-9A-Fa-f]{6}$` (sRGB hex). `bool`: boolean literal. `enum`: `options` (2–12 unique strings, 1–24 chars each), `default` in `options`. |
| `presets[]` (`E208`) | `<= 16` items; keys `name` (unique, 1–48 chars), `values` (object). **Reference `enum` params strictly by option label string — never integer index.** Omitted params fall back to defaults. |
| Trial Render (`W711`/`E712`) | `64x64` warm-up + **12 frames** at `360x640` through real HDR + Bloom + Composite (`uQuality == 1` Balanced). Median `> 100 ms` -> `W711`; single frame `> 1000 ms` -> `E712` (both `5x` relaxed on software renderers). |

---

## 3. Mobile GPU Performance Engineering (Real 3K Tablet / Adreno 825 Lessons)

Full-screen 3K tablets at `Ultra (1.0x)` shade **~6.5M `RGBA16F` pixels per frame**. On real hardware (`Adreno 825`), `EVENT HORIZON v1.0.0` (a ~20 KB shader running 100+ geodesic steps with repeated in-loop 3D volumetric FBM noise) collapsed to **`19.4 FPS` (`51.8 ms/frame`) in half-screen Studio** and severe lag on the Home screen. Switching to exact equatorial plane crossings + lean shaders brought it to **zero-lag 60 FPS** while *increasing* visual sharpness.

### Hard Performance Rules

- **Keep `scene.frag` lean (~8–15 KB):** Minimize live registers, large struct outputs, and duplicated helper branches to keep Adreno/Mali wave occupancy high.
- **Exact analytical crossings > repeated in-loop volumetric noise:** Track `prevPos` and `pos` during raymarching. Evaluate expensive 2D polar/spiral FBM **only** at exact crossings (e.g., `prevPos.y * pos.y <= 0.0`, `tHit = clamp(prevPos.y / (prevPos.y - pos.y), 0.0, 1.0)` — typically **1–2 hits per pixel**, not 20–40). Pair with analytical segment closest-approach (`tClose = clamp(-dot(prevPos, seg) / max(dot(seg, seg), 1e-6), 0.0, 1.0)`) for razor-sharp silhouettes and photon rings at every tier.
- **Scale `uQuality` cleanly without breaking `Battery` (`uQuality == 0`):**
  - Target lean fixed-bound loops (e.g., `~36–40` steps Battery / `~50–56` Balanced / `~64–72` Ultra; `2 / 3 / 4` FBM octaves) using compile-time max bounds (`for (int i = 0; i < 68; i++) { if (i >= maxSteps) break; ... }`).
  - **Never** rely on sparse volumetric stepping that skips thin geometry — it produces ugly **dotted/stepped concentric rings** on Battery tier. Analytical crossings eliminate stepping artifacts completely even at 38 steps.
- **Early escape & occlusion culling:** Break immediately when absorbed (`r < rs * 1.01`), diverging outward (`r > escapeR && dot(pos, vel) > 0.0`), or saturated (`transmittance < 0.015`). **Skip background/starfield/nebula evaluation completely** for captured or opaque rays.
- **Fast procedural hashes only:** Use multiply-fract dot-product hashes (`hash21`, `hash31`, `hash33`). Avoid `sin`-heavy trig hashes and expensive 27-cell 3D Voronoi neighbor loops.
- **Time-wrap stability:** `uTime` runs in `[0, 14400)`. Wrap rotational angles with `mod(uTime * rate, TAU)` so filaments never lose precision or over-wind after hours visible.

### Canonical Mobile-Fast GLSL Idioms (`samples/event-horizon/scene.frag`)

```glsl
vec3 safeNorm(vec3 v) {
    float l2 = dot(v, v);
    return (l2 > 1e-10) ? (v * inversesqrt(l2)) : vec3(0.0, 0.0, 1.0);
}

// Fast dot-product hash (zero sin() calls)
float hash21(vec2 p) {
    vec3 p3 = fract(vec3(p.xyx) * 0.1031);
    p3 += dot(p3, p3.yzx + 33.33);
    return fract((p3.x + p3.y) * p3.z);
}

// Inside fixed-bound march loop: exact plane crossing + analytical closest approach
vec3 seg = pos - prevPos;
float tClose = clamp(-dot(prevPos, seg) / max(dot(seg, seg), 1e-6), 0.0, 1.0);
float segMinR = length(prevPos + seg * tClose);
if (prevPos.y * pos.y <= 0.0) {
    float denom = prevPos.y - pos.y;
    float tHit = (abs(denom) > 1e-6) ? clamp(prevPos.y / denom, 0.0, 1.0) : 0.5;
    vec3 hitPos = mix(prevPos, pos, tHit);
    // Evaluate crisp 2D polar/spiral FBM here (1-2 hits/pixel, not 30+)
}
```

---

## 4. 3D Camera, Gyroscope (`uGyro`), Physics (`uPhysics`), Wake (`uScreenOnTime`) & Lock/Home Choreography (`uLockState`, `uUnlockPulse`)

- **True 3D parallax (never 2D shifting):** Anchor hero 3D geometry strictly at world origin `(0.0, 0.0, 0.0)`. Orbit the 3D camera (`yaw` / `pitch` / `camDist`) using `uGyro` and `(uScroll - 0.5)`. Never fake parallax by translating UV coordinates on a flat 2D quad.
- **Seamless 3D backgrounds:** Sample skyboxes, dust bands, and starfields from the escaped **3D ray direction `safeNorm(vel)`**. Never map naive 2D `atan(d.z, d.x)` UVs (causes polar pinch and longitude seams). If a `sampler2D` equirectangular texture is truly unavoidable with `mipmaps: true`, unwrap `dFdx`/`dFdy` across the `0 <-> 1` wrap seam and sample via `textureGrad()` (see `docs/VTR_SPEC.md` §4).
- **Canonical Lock/Home/Wake/Physics contract (100% consistent across `VTR_SPEC.md`, `LockSignal.kt`, `SpringPhysics.kt`, `Studio`, and shaders):**
  - `uLockState == 0.0`: **Lock Screen / Off** — distinct, calm, moody resting vantage (e.g. elevated pitch, rotated yaw, counter-tilted roll, slightly closer framing). Stays **steady** when the screen wakes while still on the Lock Screen (`ACTION_SCREEN_ON` with keyguard locked does **not** animate `uLockState`).
  - `uLockState == 1.0`: **Home Screen / Unlocked** — iconic hero framing (intentional diagonal roll, dramatic low-angle perspective — avoid flat horizontal or top-down oval compositions).
  - `uLockState: 0.0 -> 1.0` (eased over `0.8 s` on actual unlock): smooth 3D orbital glide along yaw, pitch, roll, and distance.
  - `uUnlockPulse` (`0 -> 1 -> 0` over `1.5 s`, peaking at `0.3 s`): drives subtle camera follow-through arc and refined optical shimmer/ripple — this also makes Studio's **Simulate unlock** button visibly preview the motion even when `uLockState` is already `1.0`.
  - `uScreenOnTime` (`[0.0, 3600.0]` seconds): resets to `0.0` on `ACTION_SCREEN_ON` or returning to visibility after screen-off and increments smoothly while visible. Use Studio's **Simulate wake** button (next to **Simulate unlock**) to preview lock-screen wake animations.
  - `uPhysics` (`[-1.0, 1.0]^2`): zero-allocation CPU-side spring-damper driven by gyroscope velocity (`deltaGyro / dt`), tuned slightly overdamped (`zeta = 1.10`) for natural settling without rubbery bounce.
- **Always expose an unlock toggle:** Provide a `bool` param such as `pUnlockSweep` (default `true`) so users can lock the Home hero angle if preferred. Keep a subtle shimmer on `uUnlockPulse` even when camera sweep is off.

---

## 5. Visual Craft, HDR Bloom & Studio UX Anti-Patterns

- **Calibrated linear HDR & Dual-Kawase Bloom:** Default to `"tonemap": "aces"`, `"exposure": 1.0–1.1`, `"bloom": { "enabled": true, "threshold": 1.0–1.1, "knee": 0.5–0.55, "intensity": 0.65–0.75, "radius": 0.85 }`. Author focal highlights in **`1.5–4.5` linear HDR** so rims and filaments glow like cinema optics while deep space stays pure obsidian `#000000` (never clipped white wash).
- **No hollow / detached silhouette gaps:** Bridge luminous transitions (e.g. plunging-region corona) tightly right up against the hero silhouette/critical curve, and smoothly attenuate background stars near occlusion/lensing boundaries (`smoothstep(0.22, 1.45, ringDist)`) so stray pinpoint stars never poke through an awkward empty ring.
- **Short single-word `enum` labels:** Studio renders `<= 4` enum options as a segmented control. Multi-word labels (`"Quasar Blue"`, `"Obsidian Silver"`) **truncate/ellipsize** on narrow widths. Use crisp single words: `["Gargantua", "Quasar", "Crimson", "Obsidian"]`.
- **Direct color authority:** User `color` parameters (`pCoreColor`, `pOuterColor`, etc.) **must** directly and visibly recolor the focal scene in every mood/palette preset. Treat `pPalette` enums strictly as secondary tonal/temperature bias and ambient nebula tint — never hardcode palette overrides that ignore user color picks.

---

## 6. Zero-Friction Authoring, Validation & Delivery Pipeline

Execute these exact 5 steps in order for every package:

1. **Author source files** under `samples/<id>/`:
   - `samples/<id>/manifest.json` (Schema 1, zero unknown keys, curated 3-group params, 3–4 presets).
   - `samples/<id>/scene.frag` (pure ASCII GLSL ES 3.00, 100% procedural unless textures are truly required).
   - **Omit `preview.webp`** so Vitro's `GlValidator` captures a crisp native post-processed thumbnail at import.
2. **Compile-check GLSL ES 3.00:**
   ```bash
   glslangValidator -S frag samples/<id>/scene.frag
   ```
   Must exit `0` with **zero errors and zero warnings**.
3. **Audit schema, bounds, ASCII, and active uniform reflection** against `ManifestValidator.kt`, `ShaderSourceRules.kt`, and `UniformReflectionValidator.kt`:
   - Verify strict allowed keys, regexes, `min < max`, `min <= default <= max`, valid `#RRGGBB` hex colors, preset `enum` values strictly **by label**, pure ASCII, single `out vec4 fragColor;`, and every declared `p*` / legacy `t*` actively referenced in the shader body (zero `W510`). Slot textures (`uTex0`..`uTex3`, `uTex0Size`..`uTex3Size`) are optional in shaders.
4. **Pack root-level `.vtr` archive** (never wrap in a parent directory prefix, never include hidden junk):
   ```bash
   cd samples/<id> && rm -f <id>.vtr && zip -9 -X <id>.vtr manifest.json scene.frag
   unzip -l <id>.vtr
   ```
   Confirm only `manifest.json` and `scene.frag` appear at the archive root (plus `assets/*` or `textures/*` if used).
5. **Commit, push to `main`, and verify CI:**
   - Ensure zero unintended edits under `app/` or `gradle/`.
   - Confirm GitHub Actions CI (`Build, Unit Tests & Lint` + `Instrumented Tests`) passes green, including the automated assertion that built APKs contain **`0` bundled `.vtr` files**.

**On-device rejection fix loop:** If Vitro rejects an imported `.vtr` (or flags `W510`/`W711`), tap **Copy report** in the error dialog and paste the Markdown report into your AI chat:

```text
Fix this Vitro .vtr package using the validation report below. Keep the package id,
visual design, and performance budgets intact; fix the exact code/line/jsonPath and
return only the updated manifest.json and/or scene.frag.
[PASTE COPY REPORT MARKDOWN]
```

---

## 7. Pre-Delivery Self-Audit Checklist

- [ ] **Empty-APK & archive layout:** Files live strictly under `samples/<id>/`; `unzip -l <id>.vtr` shows only root-level `manifest.json` + `scene.frag` (plus optional `assets/*` or `textures/*`; no parent folder, no hidden files, no `preview.webp`, zero edits in `app/`).
- [ ] **GLSL ES 3.00 clean compile:** `#version 300 es` line 1, pure ASCII, no `#extension`/`gl_FragColor`/`texture2D`, single `out vec4 fragColor;`, `glslangValidator -S frag` exits `0` with 0 warnings.
- [ ] **Zero `NaN`/`Inf` & safe HDR:** Strict float literals, guarded divisions/`pow`/`sqrt`/`log`/`normalize`, RGB clamped to `[0.0, 24.0]`, alpha `1.0`.
- [ ] **Zero `E2xx` / `W510`:** Strict Schema 1 keys only (`ignoreUnknownKeys = false`), preset `enum` refs use label strings, every `p*` / legacy `t*` uniform is actively used in shader output math, and optional v1.1 textures stay within `2048x2048`, `16 MB`/file, `64 MB` total decoded.
- [ ] **3K mobile performance:** Lean `scene.frag` (~8–15 KB), exact analytical intersections/plane crossings (not repeated in-loop 3D volumetric noise), bounded `uQuality` tiers (`~36–40 / ~50–56 / ~64–72` steps), fast dot-product hashes, background skipped for occluded/captured rays, zero Battery-tier dots/banding.
- [ ] **3D camera, wake, physics & Lock/Home sweep:** Hero anchored at `(0,0,0)` with `uGyro`/`uScroll` orbital camera, seamless 3D escaped-ray background, `uLockState` `0.0` (Lock) -> `1.0` (Home hero roll/angle), `uUnlockPulse` follow-through shimmer for Studio `Simulate unlock`, `uScreenOnTime` tested with Studio `Simulate wake`, optional `uPhysics` motion clamped to `[-1.0, 1.0]`, plus `pUnlockSweep` toggle.
- [ ] **Visual craft & Studio UX:** Focal highlights `1.5–4.5` linear HDR under ACES + bloom with pure `#000000` shadows, no hollow star-gaps around silhouettes, short single-word segmented `enum` labels, and direct user color authority across every mood.
- [ ] **Shipped & green:** Committed and pushed to `main` with GitHub Actions CI passing green (`0` `.vtr` files in APKs).
